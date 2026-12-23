package mx.sntss1puebla.credenciales;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.stream.Collectors;

/** Standalone regression cases for the same helper used by RadioPlaybackService. */
public final class RadioQueueChecks {
    private static final String A = "song:1", B = "song:2", C = "song:3", D = "song:4";
    private static final String AD = "commercial:1";

    private static void equal(Object expected, Object actual) {
        if (!expected.equals(actual)) throw new AssertionError(expected + " != " + actual);
    }

    private static List<String> shuffle(List<String> tail, List<String> ranked) {
        return RadioQueueOrder.rankedTail(tail, ranked, x -> x, true);
    }

    private static List<String> refresh(List<String> queue, int index, List<String> catalog) {
        return RadioQueueOrder.refreshedTail(queue, index, catalog, Set.of(), x -> x);
    }

    public static void main(String[] args) {
        equal(List.of(), shuffle(List.of(), List.of()));
        equal(List.of(A), shuffle(List.of(A), List.of(A)));
        equal(List.of(AD, A), shuffle(List.of(AD, A), List.of(A)));
        equal(List.of(B, AD, A), shuffle(List.of(A, AD, B), List.of(B, A)));
        equal(List.of(B, AD, A), shuffle(List.of(A, AD, B), List.of(A, B)));
        equal(List.of(B, A, AD, A), shuffle(List.of(A, A, AD, B), List.of(B, A)));
        equal(List.of(A, B), shuffle(List.of(A, B), List.of(C, A)));
        equal(List.of(A, B), RadioQueueOrder.rankedTail(List.of(A, B), List.of(A, B), x -> x, false));
        equal(List.of(C, D), refresh(List.of(A, B, C), 1, List.of(A, B, C, D)));
        equal(List.of(D, AD, C), refresh(List.of(A, B, D, AD, C), 1, List.of(A, B, C, D)));
        equal(List.of(C), refresh(List.of(A, B, B, C, A, C), 1, List.of(A, B, C, C)));
        equal(List.of(AD, D), refresh(List.of(A, B, AD, C), 1, List.of(A, B, D)));
        equal(List.of(), refresh(List.of(A, B), 1, List.of(A, B)));
        equal(List.of("song:2/new"), RadioQueueOrder.refreshedTail(
                List.of(A, "song:2/old"), 0, List.of(A, "song:2/new"), Set.of(), x -> x.split("/")[0]));
        equal(List.of(D, AD, B, C), RadioQueueOrder.refreshedTail(
                List.of(A, B, AD, C), 0, List.of(D, A, B, C), Set.of(D), x -> x));
        System.out.println("PASS 15 targeted queue regressions");

        Random random = new Random(20261223L);
        for (int trial = 0; trial < 5000; trial++) {
            List<String> tail = new ArrayList<>();
            int n = random.nextInt(75);
            for (int i = 0; i < n; i++) {
                tail.add(random.nextInt(5) == 0 ? AD : "song:" + (1 + random.nextInt(30)));
            }
            List<String> keys = tail.stream().filter(x -> x.startsWith("song:"))
                    .distinct().collect(Collectors.toList());
            Collections.shuffle(keys, random);
            List<String> original = new ArrayList<>(tail);
            List<String> output = shuffle(tail, keys);
            equal(original, tail);
            equal(tail.size(), output.size());
            for (int i = 0; i < n; i++) if (AD.equals(tail.get(i))) equal(AD, output.get(i));
            if (keys.size() > 1) equal(false, output.equals(tail));
            equal(tail.stream().sorted().collect(Collectors.toList()),
                    output.stream().sorted().collect(Collectors.toList()));
            if (n == 0) continue;
            int current = random.nextInt(n);
            List<String> next = refresh(output, current, keys);
            List<String> rebuilt = new ArrayList<>(output.subList(0, current + 1));
            rebuilt.addAll(next);
            equal(next, refresh(rebuilt, current, keys));
            List<String> pending = next.stream().filter(x -> !x.equals(AD)).collect(Collectors.toList());
            equal(pending.size(), new LinkedHashSet<>(pending).size());
            equal(true, Collections.disjoint(output.subList(0, current + 1), pending));
        }
        System.out.println("PASS 5000 deterministic queue scenarios (seed 20261223)");
    }
}
