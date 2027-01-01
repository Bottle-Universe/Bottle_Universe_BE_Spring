package app.bottleuniverse.recommend;

import app.bottleuniverse.flavor.FlavorAxes;
import app.bottleuniverse.review.ReviewRepository;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 추천 후보 전체의 백분위 위치를 배열 하나로 펴 둔 표.
 * 후보가 13만 개를 넘어도 요청마다 모두 견줄 수 있도록, 스냅샷을 만들 때 한 번만 계산한다.
 */
public final class CandidateTable {

    static final int WIDTH = FlavorAxes.AXES.size();

    private final List<ReviewRepository.FlavorProfile> profiles;
    private final TasteSpace space;
    private final double[] positions; // 후보 × 항목. 평가가 없는 칸은 NaN

    public CandidateTable(List<ReviewRepository.FlavorProfile> profiles, TasteSpace space) {
        this.profiles = profiles;
        this.space = space;
        this.positions = new double[profiles.size() * WIDTH];
        Arrays.fill(positions, Double.NaN);
        Map<String, Integer> column = new HashMap<>();
        for (int k = 0; k < WIDTH; k++) {
            column.put(FlavorAxes.AXES.get(k), k);
        }
        for (int i = 0; i < profiles.size(); i++) {
            ReviewRepository.FlavorProfile profile = profiles.get(i);
            for (Map.Entry<String, Double> entry : profile.averages().entrySet()) {
                Integer k = column.get(entry.getKey());
                if (k != null) {
                    positions[i * WIDTH + k] = space.percentile(profile.category(), entry.getKey(), entry.getValue());
                }
            }
        }
    }

    public int size() {
        return profiles.size();
    }

    public ReviewRepository.FlavorProfile profile(int i) {
        return profiles.get(i);
    }

    public TasteSpace space() {
        return space;
    }

    double position(int i, int axis) {
        return positions[i * WIDTH + axis];
    }
}
