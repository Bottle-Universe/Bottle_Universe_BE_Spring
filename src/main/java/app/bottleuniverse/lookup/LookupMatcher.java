package app.bottleuniverse.lookup;

import app.bottleuniverse.recommend.RecommendEngine;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * {@code Bottle_Universe_BE/bottleuniverse/matcher.py}의 1:1 이식.
 * 전역 {@code corpus_size} 및 {@code product_term_stats} DF/IDF를 주입받아
 * 후보 집합에 대해 lexical(0.6 Jaccard + 0.4 Ratcliff/Obershelp) + semantic(TF-IDF 코사인) +
 * 속성 소프트 리랭크(producer/age/vintage/abv/cask)를 정확히 동일하게 계산한다.
 *
 * <p>{@code brand}가 {@code attributes.producer}와 다른 상품만 이식한 계산과 다르다. 맥주는 {@code producer}에 이름 첫머리가,
 * {@code brand}에 양조장이 있다. 라벨에서는 둘을 함께 읽기도 하고 하나만 읽기도 하므로 양쪽과 견준다.</p>
 */
public final class LookupMatcher {

    public static final int DEFAULT_CAND_LIMIT = 600;
    public static final int DEFAULT_MAX_DF = 8000;

    private final List<LookupModels.CatalogProductRecord> products;
    private final List<String> keys;
    private final List<List<String>> docTokens;
    /** {@code brand}를 {@code producer}로 바꾼 상품. 둘이 같으면 {@code null}. */
    private final List<LookupModels.CatalogProductRecord> withoutBrand;
    private final Map<String, Long> df;
    private final Map<String, Double> idf;
    private final double defaultIdf;
    private final Map<String, List<Integer>> postings;

    public LookupMatcher(
            List<LookupModels.CatalogProductRecord> products,
            Long corpusSize,
            Map<String, Long> documentFrequencies
    ) {
        this.products = products;
        this.keys = new ArrayList<>(products.size());
        this.docTokens = new ArrayList<>(products.size());
        this.withoutBrand = new ArrayList<>(products.size());
        long n = corpusSize != null ? corpusSize : products.size();

        Map<String, Long> localDf = new HashMap<>();
        this.postings = new HashMap<>();

        for (int i = 0; i < products.size(); i++) {
            LookupModels.CatalogProductRecord p = products.get(i);
            String k = p.matchKey();
            List<String> dt = docTokens(p);
            this.keys.add(k);
            this.docTokens.add(dt);
            this.withoutBrand.add(withoutBrand(p));

            Set<String> uniqueDoc = new HashSet<>(dt);
            for (String t : uniqueDoc) {
                localDf.merge(t, 1L, Long::sum);
            }

            Set<String> union = new HashSet<>(uniqueDoc);
            if (!k.isEmpty()) {
                union.addAll(List.of(k.split(" ")));
            }
            for (String t : union) {
                this.postings.computeIfAbsent(t, ignored -> new ArrayList<>()).add(i);
            }
        }

        this.df = documentFrequencies != null ? new HashMap<>(documentFrequencies) : localDf;
        this.idf = new HashMap<>(this.df.size() * 2);
        for (Map.Entry<String, Long> e : this.df.entrySet()) {
            this.idf.put(e.getKey(), Math.log((double) (n + 1) / (e.getValue() + 1)) + 1.0);
        }
        this.defaultIdf = Math.log((double) (n + 1)) + 1.0;
    }

    public record RetrievedCandidate(int index, double lex, double sem) {

        double base() {
            return 0.55 * lex + 0.45 * sem;
        }
    }

    public List<LookupModels.RankedCandidate> rank(LookupModels.LabelExtraction ex) {
        return rerank(ex, retrieve(ex));
    }

    public List<RetrievedCandidate> retrieve(LookupModels.LabelExtraction ex) {
        String qkey = ex.queryKey();
        Set<String> qset = qkey.isEmpty() ? Set.of() : new HashSet<>(List.of(qkey.split(" ")));
        String qdocStr = ex.queryDoc();
        List<String> qdoc = qdocStr.isEmpty() ? List.of() : List.of(qdocStr.split(" "));

        Set<String> qtoks = new HashSet<>(qset);
        qtoks.addAll(qdoc);

        Map<Integer, Integer> cov = new HashMap<>();
        for (String t : qtoks) {
            List<Integer> post = postings.get(t);
            if (post != null && df.getOrDefault(t, 0L) <= DEFAULT_MAX_DF) {
                for (int idx : post) {
                    cov.merge(idx, 1, Integer::sum);
                }
            }
        }
        if (cov.isEmpty()) {
            return List.of();
        }

        List<Integer> cands = cov.entrySet().stream()
                .sorted(Comparator.<Map.Entry<Integer, Integer>>comparingInt(e -> -e.getValue())
                        .thenComparingInt(Map.Entry::getKey))
                .limit(DEFAULT_CAND_LIMIT)
                .map(Map.Entry::getKey)
                .toList();

        Map<String, Double> qvec = vec(qdoc);
        List<RetrievedCandidate> out = new ArrayList<>(cands.size());
        for (int idx : cands) {
            RetrievedCandidate found = new RetrievedCandidate(
                    idx, lexScore(qkey, qset, keys.get(idx)), cosine(qvec, vec(docTokens.get(idx))));
            LookupModels.CatalogProductRecord plain = withoutBrand.get(idx);
            if (plain != null) {
                // 라벨에서 이름만 읽었으면 양조장의 단어가 점수를 깎으므로, 더 잘 맞는 쪽을 쓴다.
                RetrievedCandidate byName = new RetrievedCandidate(
                        idx, lexScore(qkey, qset, plain.matchKey()), cosine(qvec, vec(docTokens(plain))));
                found = byName.base() > found.base() ? byName : found;
            }
            out.add(found);
        }
        return out;
    }

    public List<LookupModels.RankedCandidate> rerank(
            LookupModels.LabelExtraction ex,
            List<RetrievedCandidate> cands
    ) {
        Integer qAge = TextNormalizer.normAge(ex.age());
        String qProd = (ex.producer() != null && !ex.producer().isEmpty())
                ? TextNormalizer.normText(ex.producer())
                : null;
        Integer qVint = TextNormalizer.normAge(ex.vintage());

        List<LookupModels.RankedCandidate> scored = new ArrayList<>(cands.size());
        for (RetrievedCandidate c : cands) {
            LookupModels.CatalogProductRecord p = products.get(c.index());
            Map<String, Object> a = p.attributes() != null ? p.attributes() : Map.of();
            double base = c.base();
            double boost = 0.0;
            Map<String, Object> why = new LinkedHashMap<>();

            if (qProd != null && !qProd.isEmpty()) {
                Object rawProd = a.get("producer");
                String candidateProducer = (rawProd != null && !String.valueOf(rawProd).isEmpty())
                        ? String.valueOf(rawProd)
                        : p.brand();
                String pd = TextNormalizer.normText(candidateProducer);
                if (isSameName(pd, qProd) || isSameName(TextNormalizer.normText(p.brand()), qProd)) {
                    boost += 0.12;
                    why.put("producer", "+0.12 match");
                } else if (!pd.isEmpty()) {
                    boost -= 0.15;
                    why.put("producer", "-0.15 mismatch");
                }
            }

            Integer pAge = TextNormalizer.normAge(a.get("age"));
            if (qAge != null && pAge != null) {
                if (qAge.equals(pAge)) {
                    boost += 0.10;
                    why.put("age", "+0.10 match");
                } else {
                    boost -= 0.06;
                    why.put("age", "-0.06 diff");
                }
            }

            Integer pVint = TextNormalizer.normAge(a.get("vintage"));
            if (qVint != null && pVint != null) {
                if (qVint.equals(pVint)) {
                    boost += 0.10;
                    why.put("vintage", "+0.10 match");
                } else {
                    boost -= 0.05;
                    why.put("vintage", "-0.05 diff");
                }
            }

            Double attrAbv = toDouble(a.get("abv"));
            if (ex.abv() != null && attrAbv != null && Math.abs(ex.abv() - attrAbv) <= 0.5) {
                boost += 0.05;
                why.put("abv", "+0.05 match");
            }

            if (ex.cask() != null && !ex.cask().isEmpty() && a.get("cask") != null) {
                String qCask = TextNormalizer.normText(ex.cask());
                String pCask = TextNormalizer.normText(String.valueOf(a.get("cask")));
                if (!qCask.isEmpty() && pCask.contains(qCask)) {
                    boost += 0.05;
                    why.put("cask", "+0.05 match");
                }
            }

            double finalScore = Math.max(0.0, Math.min(1.0, base + boost));
            why.put("base", RecommendEngine.roundHalfEven(base, 3));
            scored.add(new LookupModels.RankedCandidate(p, finalScore, why));
        }

        scored.sort(Comparator.comparingDouble((LookupModels.RankedCandidate r) -> -r.score()));
        return scored.size() > 50 ? scored.subList(0, 50) : scored;
    }

    private Map<String, Double> vec(List<String> toks) {
        if (toks.isEmpty()) {
            return Map.of();
        }
        Map<String, Integer> tf = new HashMap<>();
        for (String t : toks) {
            tf.merge(t, 1, Integer::sum);
        }
        int len = Math.max(1, toks.size());
        Map<String, Double> v = new HashMap<>(tf.size() * 2);
        double sqSum = 0.0;
        for (Map.Entry<String, Integer> e : tf.entrySet()) {
            double w = ((double) e.getValue() / len) * idf.getOrDefault(e.getKey(), defaultIdf);
            v.put(e.getKey(), w);
            sqSum += w * w;
        }
        double norm = Math.sqrt(sqSum);
        if (norm == 0.0) {
            norm = 1.0;
        }
        for (Map.Entry<String, Double> e : v.entrySet()) {
            e.setValue(e.getValue() / norm);
        }
        return v;
    }

    private static double cosine(Map<String, Double> a, Map<String, Double> b) {
        if (a.isEmpty() || b.isEmpty()) {
            return 0.0;
        }
        Map<String, Double> small = a.size() <= b.size() ? a : b;
        Map<String, Double> large = a.size() <= b.size() ? b : a;
        double sum = 0.0;
        for (Map.Entry<String, Double> e : small.entrySet()) {
            Double other = large.get(e.getKey());
            if (other != null) {
                sum += e.getValue() * other;
            }
        }
        return sum;
    }

    private static boolean isSameName(String name, String typed) {
        return !name.isEmpty() && (name.contains(typed) || typed.contains(name));
    }

    private static List<String> docTokens(LookupModels.CatalogProductRecord product) {
        String text = product.docText();
        return text.isEmpty() ? List.of() : List.of(text.split(" "));
    }

    private static LookupModels.CatalogProductRecord withoutBrand(LookupModels.CatalogProductRecord product) {
        Object producer = product.attributes() != null ? product.attributes().get("producer") : null;
        if (producer == null || String.valueOf(producer).isBlank() || String.valueOf(producer).equals(product.brand())) {
            return null;
        }
        return product.withBrand(String.valueOf(producer));
    }

    private static double lexScore(String qkey, Set<String> qset, String k) {
        Set<String> kset = k.isEmpty() ? Set.of() : new HashSet<>(List.of(k.split(" ")));
        Set<String> union = new HashSet<>(qset);
        union.addAll(kset);
        double jac = 0.0;
        if (!union.isEmpty()) {
            int inter = 0;
            for (String t : qset) {
                if (kset.contains(t)) {
                    inter++;
                }
            }
            jac = (double) inter / union.size();
        }
        double ratio = SequenceMatcher.ratio(qkey, k);
        return 0.6 * jac + 0.4 * ratio;
    }

    private static Double toDouble(Object v) {
        if (v == null) {
            return null;
        }
        if (v instanceof Number n) {
            return n.doubleValue();
        }
        try {
            return Double.parseDouble(String.valueOf(v));
        } catch (NumberFormatException ex) {
            return null;
        }
    }
}
