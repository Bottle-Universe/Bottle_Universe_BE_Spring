package app.bottleuniverse.lookup;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Python {@code difflib.SequenceMatcher(None, a, b).ratio()}의 Ratcliff/Obershelp 알고리즘 정밀 이식.
 * UTF-32 코드포인트 배열({@code codePoints()}) 단위로 비교하여 CJK 확장 B 한자 및 이모지에서도
 * Python 문자열과 동일한 비율을 계산한다 (라벨 매칭 키 기준 200코드포인트 미만 대상).
 */
public final class SequenceMatcher {

    private SequenceMatcher() {
    }

    public static double ratio(String a, String b) {
        if (a == null) {
            a = "";
        }
        if (b == null) {
            b = "";
        }
        int[] acp = a.codePoints().toArray();
        int[] bcp = b.codePoints().toArray();
        int totalLen = acp.length + bcp.length;
        if (totalLen == 0) {
            return 1.0;
        }
        if (acp.length == 0 || bcp.length == 0) {
            return 0.0;
        }
        if (a.equals(b)) {
            return 1.0;
        }

        Map<Integer, List<Integer>> b2j = new HashMap<>();
        for (int i = 0; i < bcp.length; i++) {
            b2j.computeIfAbsent(bcp[i], k -> new ArrayList<>()).add(i);
        }

        int matches = 0;
        Deque<int[]> queue = new ArrayDeque<>();
        queue.push(new int[]{0, acp.length, 0, bcp.length});

        while (!queue.isEmpty()) {
            int[] range = queue.pop();
            int alo = range[0], ahi = range[1], blo = range[2], bhi = range[3];
            int[] best = findLongestMatch(acp, b2j, alo, ahi, blo, bhi);
            int i = best[0], j = best[1], k = best[2];
            if (k > 0) {
                matches += k;
                if (alo < i && blo < j) {
                    queue.push(new int[]{alo, i, blo, j});
                }
                if (i + k < ahi && j + k < bhi) {
                    queue.push(new int[]{i + k, ahi, j + k, bhi});
                }
            }
        }
        return (2.0 * matches) / totalLen;
    }

    private static int[] findLongestMatch(
            int[] a,
            Map<Integer, List<Integer>> b2j,
            int alo, int ahi, int blo, int bhi
    ) {
        int bestI = alo;
        int bestJ = blo;
        int bestSize = 0;

        Map<Integer, Integer> j2len = new HashMap<>();
        for (int i = alo; i < ahi; i++) {
            Map<Integer, Integer> newJ2len = new HashMap<>();
            List<Integer> positions = b2j.get(a[i]);
            if (positions != null) {
                for (int j : positions) {
                    if (j < blo) {
                        continue;
                    }
                    if (j >= bhi) {
                        break;
                    }
                    int k = j2len.getOrDefault(j - 1, 0) + 1;
                    newJ2len.put(j, k);
                    if (k > bestSize) {
                        bestI = i - k + 1;
                        bestJ = j - k + 1;
                        bestSize = k;
                    }
                }
            }
            j2len = newJ2len;
        }
        return new int[]{bestI, bestJ, bestSize};
    }
}
