package app.bottleuniverse.review;

import app.bottleuniverse.common.error.ApiException;
import app.bottleuniverse.common.error.ErrorCode;
import app.bottleuniverse.flavor.FlavorAxes;
import app.bottleuniverse.recommend.RecommendEngine;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

@Service
public class ReviewService {

    private final JdbcClient jdbcClient;
    private final ReviewRepository reviewRepository;
    private final ReviewRequestParser requestParser;
    private final ReviewProperties reviewProperties;
    private final ApplicationEventPublisher eventPublisher;

    public ReviewService(
            JdbcClient jdbcClient,
            ReviewRepository reviewRepository,
            ReviewRequestParser requestParser,
            ReviewProperties reviewProperties,
            ApplicationEventPublisher eventPublisher
    ) {
        this.jdbcClient = jdbcClient;
        this.reviewRepository = reviewRepository;
        this.requestParser = requestParser;
        this.reviewProperties = reviewProperties;
        this.eventPublisher = eventPublisher;
    }

    public ReviewDtos.ReviewPageOut listProductReviews(String productId, int limit, String cursor) {
        requireReviewableProduct(productId);
        ReviewRepository.ReviewPage page = reviewRepository.listProductReviews(productId, limit, cursor);
        return new ReviewDtos.ReviewPageOut(page.items(), page.nextCursor());
    }

    public ReviewDtos.ReviewPageOut listMyReviews(String userId, int limit, String cursor) {
        ReviewRepository.ReviewPage page = reviewRepository.listUserReviews(userId, limit, cursor);
        return new ReviewDtos.ReviewPageOut(page.items(), page.nextCursor());
    }

    public ReviewDtos.ReviewOut getMyReview(String userId, String productId) {
        UUID reviewId = jdbcClient.sql("""
                SELECT id FROM product_reviews WHERE user_id = :userId AND product_id = :productId
                """)
                .param("userId", userId)
                .param("productId", productId)
                .query(UUID.class)
                .optional()
                .orElseThrow(() -> new ApiException(ErrorCode.REVIEW_NOT_FOUND));
        ReviewDtos.ReviewOut found = reviewRepository.findReviewOutById(reviewId, false);
        if (found == null) {
            throw new ApiException(ErrorCode.REVIEW_NOT_FOUND);
        }
        return found;
    }

    @Transactional
    public ReviewDtos.ReviewOut createReview(String userId, String productId, JsonNode rawBody) {
        ReviewDtos.ParsedReviewRequest payload = requestParser.parse(rawBody);
        requireReviewableProduct(productId);

        LockedReview existing = findLockedReview(userId, productId);
        if (existing != null) {
            throw new ApiException(ErrorCode.REVIEW_ALREADY_EXISTS);
        }

        UUID reviewId = UUID.randomUUID();
        OffsetDateTime now = nowUtc();
        try {
            if (payload instanceof ReviewDtos.ShortReviewPayload shortPayload) {
                jdbcClient.sql("""
                        INSERT INTO product_reviews
                            (id, user_id, product_id, review_type, body, content_version,
                             analysis_status, analysis_attempts, analysis_error_code, analysis_available_at, analyzed_at,
                             created_at, updated_at)
                        VALUES
                            (:id, :userId, :productId, 'short', NULL, 1,
                             'not_required', 0, NULL, NULL, NULL, :now, :now)
                        """)
                        .param("id", reviewId)
                        .param("userId", userId)
                        .param("productId", productId)
                        .param("now", now)
                        .update();
                upsertShortObservation(reviewId, productId, shortPayload.scores(), now);
                eventPublisher.publishEvent(new FlavorObservationChangedEvent(productId));
            } else if (payload instanceof ReviewDtos.LongReviewPayload longPayload) {
                jdbcClient.sql("""
                        INSERT INTO product_reviews
                            (id, user_id, product_id, review_type, body, content_version,
                             analysis_status, analysis_attempts, analysis_error_code, analysis_available_at, analyzed_at,
                             created_at, updated_at)
                        VALUES
                            (:id, :userId, :productId, 'long', :body, 1,
                             'pending', 0, NULL, :now, NULL, :now, :now)
                        """)
                        .param("id", reviewId)
                        .param("userId", userId)
                        .param("productId", productId)
                        .param("body", longPayload.body())
                        .param("now", now)
                        .update();
            }
        } catch (DataIntegrityViolationException ex) {
            if (isUniqueReviewViolation(ex)) {
                throw new ApiException(ErrorCode.REVIEW_ALREADY_EXISTS);
            }
            throw ex;
        }

        ReviewDtos.ReviewOut found = reviewRepository.findReviewOutById(reviewId, false);
        if (found == null) {
            throw new ApiException(ErrorCode.REVIEW_NOT_FOUND);
        }
        return found;
    }

    @Transactional
    public ReviewDtos.ReviewOut replaceReview(String userId, String productId, JsonNode rawBody) {
        ReviewDtos.ParsedReviewRequest payload = requestParser.parse(rawBody);
        requireReviewableProduct(productId);

        LockedReview review = findLockedReview(userId, productId);
        if (review == null) {
            throw new ApiException(ErrorCode.REVIEW_NOT_FOUND);
        }

        OffsetDateTime now = nowUtc();
        if (payload instanceof ReviewDtos.ShortReviewPayload shortPayload) {
            boolean typeChanged = !"short".equals(review.reviewType());
            int nextVersion = typeChanged ? review.contentVersion() + 1 : review.contentVersion();
            jdbcClient.sql("""
                    UPDATE product_reviews
                    SET review_type = 'short',
                        body = NULL,
                        content_version = :ver,
                        analysis_status = 'not_required',
                        analysis_error_code = NULL,
                        analysis_available_at = NULL,
                        analyzed_at = NULL,
                        updated_at = :now
                    WHERE id = :id
                    """)
                    .param("ver", nextVersion)
                    .param("now", now)
                    .param("id", review.id())
                    .update();
            upsertShortObservation(review.id(), productId, shortPayload.scores(), now);
            eventPublisher.publishEvent(new FlavorObservationChangedEvent(productId));
        } else if (payload instanceof ReviewDtos.LongReviewPayload longPayload) {
            boolean changed = !"long".equals(review.reviewType()) || !Objects.equals(review.body(), longPayload.body());
            if (changed) {
                jdbcClient.sql("""
                        UPDATE product_reviews
                        SET review_type = 'long',
                            body = :body,
                            content_version = :ver,
                            analysis_status = 'pending',
                            analysis_attempts = 0,
                            analysis_error_code = NULL,
                            analysis_available_at = :now,
                            analyzed_at = NULL,
                            updated_at = :now
                        WHERE id = :id
                        """)
                        .param("body", longPayload.body())
                        .param("ver", review.contentVersion() + 1)
                        .param("now", now)
                        .param("id", review.id())
                        .update();
                int dropped = dropObservation(review.id());
                if (dropped > 0) {
                    eventPublisher.publishEvent(new FlavorObservationChangedEvent(productId));
                }
            } else {
                jdbcClient.sql("UPDATE product_reviews SET updated_at = :now WHERE id = :id")
                        .param("now", now)
                        .param("id", review.id())
                        .update();
            }
        }

        return reviewRepository.findReviewOutById(review.id(), false);
    }

    @Transactional
    public void deleteReview(String userId, String productId) {
        // Allowed even when the product is inactive (owner can always delete their own review)
        LockedReview review = findLockedReview(userId, productId);
        if (review == null) {
            throw new ApiException(ErrorCode.REVIEW_NOT_FOUND);
        }
        int dropped = dropObservation(review.id());
        jdbcClient.sql("DELETE FROM product_reviews WHERE id = :id")
                .param("id", review.id())
                .update();
        if (dropped > 0) {
            eventPublisher.publishEvent(new FlavorObservationChangedEvent(productId));
        }
    }

    @Transactional
    public ReviewDtos.ReviewOut retryReviewAnalysis(String userId, String productId) {
        requireReviewableProduct(productId);
        LockedReview review = findLockedReview(userId, productId);
        if (review == null) {
            throw new ApiException(ErrorCode.REVIEW_NOT_FOUND);
        }
        if (!"long".equals(review.reviewType()) || !"failed".equals(review.analysisStatus())) {
            throw new ApiException(ErrorCode.ANALYSIS_NOT_RETRYABLE);
        }
        OffsetDateTime now = nowUtc();
        jdbcClient.sql("""
                UPDATE product_reviews
                SET analysis_status = 'pending',
                    analysis_attempts = 0,
                    analysis_error_code = NULL,
                    analysis_available_at = :now
                WHERE id = :id
                """)
                .param("now", now)
                .param("id", review.id())
                .update();
        return reviewRepository.findReviewOutById(review.id(), false);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public ReviewDtos.ProductFlavorOut getProductFlavor(String productId) {
        requireReviewableProduct(productId);
        ReviewRepository.FlavorAggregate agg = reviewRepository.aggregateProductFlavor(productId);
        List<ReviewDtos.FlavorAxisStatOut> axes = new ArrayList<>(FlavorAxes.AXES.size());
        for (String axis : FlavorAxes.AXES) {
            Double rawAvg = agg.average(axis);
            Double rounded = rawAvg != null ? RecommendEngine.roundHalfEven(rawAvg, 2) : null;
            axes.add(new ReviewDtos.FlavorAxisStatOut(
                    axis,
                    FlavorAxes.label(axis),
                    rounded,
                    agg.counts().getOrDefault(axis, 0L)
            ));
        }
        int minUserReviews = reviewProperties.getFlavorMinUserReviews();
        return new ReviewDtos.ProductFlavorOut(
                productId,
                axes,
                agg.reviewCount(),
                agg.userReviewCount(),
                agg.appScoredReviewCount(),
                agg.externalScoredReviewCount(),
                agg.aiEvaluationCount(),
                minUserReviews,
                agg.userReviewCount() < minUserReviews,
                agg.aiEvaluationCount() > 0
        );
    }

    public void requireReviewableProduct(String productId) {
        Boolean active = jdbcClient.sql("SELECT is_active FROM products WHERE id = :id")
                .param("id", productId)
                .query(Boolean.class)
                .optional()
                .orElse(null);
        if (!Boolean.TRUE.equals(active)) {
            throw new ApiException(ErrorCode.PRODUCT_NOT_FOUND);
        }
    }

    private LockedReview findLockedReview(String userId, String productId) {
        return jdbcClient.sql("""
                SELECT id, review_type, body, content_version, analysis_status
                FROM product_reviews
                WHERE user_id = :userId AND product_id = :productId
                FOR UPDATE
                """)
                .param("userId", userId)
                .param("productId", productId)
                .query((rs, rowNum) -> new LockedReview(
                        rs.getObject("id", UUID.class),
                        rs.getString("review_type"),
                        rs.getString("body"),
                        rs.getInt("content_version"),
                        rs.getString("analysis_status")
                ))
                .optional()
                .orElse(null);
    }

    private void upsertShortObservation(UUID reviewId, String productId, Map<String, Integer> scores, OffsetDateTime now) {
        UUID existingId = jdbcClient.sql("SELECT id FROM flavor_observations WHERE review_id = :reviewId FOR UPDATE")
                .param("reviewId", reviewId)
                .query(UUID.class)
                .optional()
                .orElse(null);

        if (existingId == null) {
            var spec = jdbcClient.sql("""
                    INSERT INTO flavor_observations (
                        id, product_id, review_id, source_type, source_key, review_content_version,
                        sweet, acidity, umami, tannin, body,
                        carbonation, alcohol, finish, fruity, floral_herbal,
                        nutty_roasted, oak_vanilla, spicy, yeast_earthy, peat_smoky,
                        model_name, prompt_version, input_hash, evidence, created_at, updated_at
                    ) VALUES (
                        :id, :productId, :reviewId, 'short_review', NULL, NULL,
                        :sweet, :acidity, :umami, :tannin, :body,
                        :carbonation, :alcohol, :finish, :fruity, :floral_herbal,
                        :nutty_roasted, :oak_vanilla, :spicy, :yeast_earthy, :peat_smoky,
                        NULL, NULL, NULL, '{}'::jsonb, :now, :now
                    )
                    """)
                    .param("id", UUID.randomUUID())
                    .param("productId", productId)
                    .param("reviewId", reviewId)
                    .param("now", now);
            for (String axis : FlavorAxes.AXES) {
                spec = spec.param(axis, scores.get(axis));
            }
            spec.update();
        } else {
            var spec = jdbcClient.sql("""
                    UPDATE flavor_observations
                    SET source_type = 'short_review',
                        review_content_version = NULL,
                        sweet = :sweet, acidity = :acidity, umami = :umami, tannin = :tannin, body = :body,
                        carbonation = :carbonation, alcohol = :alcohol, finish = :finish, fruity = :fruity,
                        floral_herbal = :floral_herbal, nutty_roasted = :nutty_roasted, oak_vanilla = :oak_vanilla,
                        spicy = :spicy, yeast_earthy = :yeast_earthy, peat_smoky = :peat_smoky,
                        model_name = NULL, prompt_version = NULL, input_hash = NULL, evidence = '{}'::jsonb,
                        updated_at = :now
                    WHERE id = :id
                    """)
                    .param("id", existingId)
                    .param("now", now);
            for (String axis : FlavorAxes.AXES) {
                spec = spec.param(axis, scores.get(axis));
            }
            spec.update();
        }
    }

    private int dropObservation(UUID reviewId) {
        return jdbcClient.sql("DELETE FROM flavor_observations WHERE review_id = :reviewId")
                .param("reviewId", reviewId)
                .update();
    }

    private static boolean isUniqueReviewViolation(DataIntegrityViolationException ex) {
        Throwable cur = ex;
        while (cur != null) {
            if (cur instanceof SQLException sqlEx && "23505".equals(sqlEx.getSQLState())) {
                return true;
            }
            cur = cur.getCause();
        }
        return false;
    }

    private static OffsetDateTime nowUtc() {
        return OffsetDateTime.now(ZoneOffset.UTC);
    }

    private record LockedReview(UUID id, String reviewType, String body, int contentVersion, String analysisStatus) {
    }
}
