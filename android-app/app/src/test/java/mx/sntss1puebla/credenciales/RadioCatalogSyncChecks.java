package mx.sntss1puebla.credenciales;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Random;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/** JVM entry point. No Android, JUnit, portal, credentials or audio required. */
public final class RadioCatalogSyncChecks {
    private static final String A = "song:1", B = "song:2", C = "song:3", D = "song:4";
    private static final String AD = "commercial:7", AD2 = "commercial:8";
    private static final List<String> ALL = List.of(A, B, C, D);
    private static final Function<List<String>, List<String>> RANK = music -> {
        List<String> copy = new ArrayList<>(music);
        copy.sort(Collections.reverseOrder()); // observable test double, not production tiers
        return copy;
    };

    private static void eq(Object expected, Object actual) {
        if (!Objects.equals(expected, actual)) throw new AssertionError(expected + " != " + actual);
    }

    private static List<String> tail(List<String> queue, int current, List<String> catalog) {
        return RadioCatalogSync.changedTail(queue, current, catalog, s -> s, RANK);
    }

    private static void missedDelta() {
        // If the old service skipped an ad, the next poll saw the same IDs.
        // Replay its empty-delta path using the existing queue helper.
        List<String> afterAd = List.of(A, B, C);
        eq(List.of(C, D), RadioQueueOrder.refreshedTail(afterAd, 1, ALL, Set.of(), x -> x));
        // Even with that same catalog, D must enter the live ranking exactly once.
        eq(List.of(D, C), tail(afterAd, 1, ALL));
        eq(null, tail(List.of(A, B, D, C), 1, ALL));
    }

    private static void cachePolicy() {
        long mib = RadioCachePlan.MIB;
        eq(10240L * mib, RadioCachePlan.CAPACITY);
        eq(true, RadioCachePlan.fits(30 * mib, 18 * mib, 5 * 1024 * mib, 268 * mib));
        eq(false, RadioCachePlan.fits(30 * mib, 17 * mib, 5 * 1024 * mib, 268 * mib));
        eq(false, RadioCachePlan.fits(1, 0, RadioCachePlan.CAPACITY, 500 * mib));
    }

    private static void commercials() {
        RadioCapsuleCadence cadence = new RadioCapsuleCadence();
        for (int i = 1; i <= 9; i++) cadence.enterSong(B, true, false);
        // The ninth boundary owns B. Even a higher-ranked arrival must not steal it.
        eq(List.of(B, D, AD2, C), tail(List.of(A, AD, B, C, AD2), 1, ALL));
        eq(null, tail(List.of(A, AD, B, D, AD2, C), 1, ALL));
        cadence.enterSong(B, false, true);
        eq(RadioCapsuleCadence.Slot.FACT, cadence.take(B, false));
        eq(null, cadence.take(B, true));
        eq(List.of(D, C), tail(List.of(A, AD, B, C), 1, List.of(A, C, D)));
        eq(List.of(B, D, C, A), tail(List.of(AD, B, A, C), 0, ALL));
        eq(List.of(D, C, B), tail(List.of(A, AD), 1, ALL));
        eq(List.of(D, C), tail(List.of(A, B, C), 1, ALL)); // ad finished before dispatch
    }

    private static void voice() {
        RadioCapsulePlayback voice = new RadioCapsulePlayback();
        long token = voice.start();
        eq(List.of(D, C), tail(List.of(A, B, C), 1, ALL));
        eq(true, voice.waitingToStart(token));
        eq(true, voice.markAudible(token));
        eq(List.of(D, C), tail(List.of(A, B, C), 1, List.of(A, A, B, C, D, D)));
        eq(token, voice.getActiveId());
        eq(true, voice.isAudible());
        eq(null, tail(List.of(A, B, D, C), 1, ALL));
        eq(true, voice.stop());
        eq(false, voice.markAudible(token));
    }

    private static void disconnect() {
        eq(false, RadioCatalogSync.accept(false, true, false, true));
        eq(false, RadioCatalogSync.accept(false, false, true, true));
        eq(false, RadioCatalogSync.accept(true, false, false, true)); // stale fallback
        eq(true, RadioCatalogSync.accept(true, false, false, false)); // cold start
        eq(true, RadioCatalogSync.accept(true, false, true, true)); // playable subset
        eq(true, RadioCatalogSync.accept(true, true, false, true));
        eq(List.of(C), tail(List.of(A, B, C), 0, List.of(A, C)));
        eq(List.of(D, C, B), tail(List.of(A, C), 0, ALL));
        eq(null, tail(List.of(A, D, C, B), 0, ALL));
        eq(List.of(D, B), tail(List.of(A, C), 1, ALL));
        eq(List.of(B, D, C), tail(List.of(A, AD, B), 1, ALL));
        eq(List.of(B + "/cache192"), RadioCatalogSync.changedTail(List.of(A, B + "/net320"),
                0, List.of(A, B + "/cache192"), x -> x.split("/")[0],
                songs -> { throw new AssertionError("metadata-only shuffle"); }));
    }

    private static void reconnect() {
        RadioCatalogSync.Reconnect state = new RadioCatalogSync.Reconnect(true);
        eq(false, state.networkChanged(true, false));
        eq(false, state.networkChanged(false, false));
        eq(true, state.networkChanged(true, false));
        eq(false, state.networkChanged(true, true));
        eq(false, state.onRequestFinished());
        eq(false, state.networkChanged(false, true));
        eq(false, state.networkChanged(true, true));
        eq(false, state.networkChanged(true, true));
        eq(true, state.onRequestFinished());
        eq(false, state.onRequestFinished());
        eq(false, state.networkChanged(false, true));
        eq(false, state.networkChanged(true, true));
        eq(false, state.networkChanged(false, true));
        eq(false, state.onRequestFinished());
        eq(true, new RadioCatalogSync.Reconnect(false).networkChanged(true, false));
    }

    private static void boundaries() {
        eq(null, tail(List.of(), 0, ALL));
        eq(null, tail(ALL, -1, ALL));
        eq(null, tail(ALL, 4, ALL));
        eq(null, tail(List.of("unknown:1", A), 0, ALL));
        eq(null, tail(ALL, 0, List.of()));
        eq(List.of(), tail(List.of(A, B), 0, List.of(A)));
        eq(List.of(D), tail(List.of(A, B, C), 2, ALL));
        eq(List.of(D, C), tail(List.of(A, B, C, C, A, B), 1, ALL));
        eq(List.of(B, C, D), RadioCatalogSync.changedTail(List.of(A, B, C), 0, ALL,
                s -> s, music -> List.of(D))); // incomplete rank must not drop items
        eq(null, RadioCatalogSync.changedTail(List.of(A, C, B, D), 0, ALL, s -> s,
                music -> { throw new AssertionError("unchanged queue was shuffled"); }));
    }

    private static void randomChecks() {
        Random random = new Random(461260L);
        for (int trial = 0; trial < 5000; trial++) {
            List<String> queue = new ArrayList<>();
            List<String> catalog = new ArrayList<>();
            int n = 1 + random.nextInt(50);
            for (int i = 0; i < n; i++) {
                queue.add(random.nextInt(4) == 0 ? "commercial:" + i : "song:" + random.nextInt(24));
                catalog.add("song:" + random.nextInt(32));
            }
            int index = random.nextInt(n);
            List<String> original = new ArrayList<>(queue);
            List<String> patch = tail(queue, index, catalog);
            eq(original, queue);
            List<String> suffix = queue.subList(index + 1, n);
            List<String> actual = patch == null ? suffix : patch;
            List<String> prefix = queue.subList(0, index + 1);
            Set<String> expected = new HashSet<>(catalog);
            expected.removeAll(prefix);
            List<String> music = actual.stream().filter(x -> x.startsWith("song:")).collect(Collectors.toList());
            eq(expected, new HashSet<>(music));
            eq(expected.size(), music.size());
            eq(suffix.stream().filter(x -> x.startsWith("commercial:")).collect(Collectors.toList()),
               actual.stream().filter(x -> x.startsWith("commercial:")).collect(Collectors.toList()));
            if (queue.get(index).startsWith("commercial:") && !suffix.isEmpty() && expected.contains(suffix.get(0)))
                eq(suffix.get(0), actual.get(0));
            List<String> applied = new ArrayList<>(prefix);
            applied.addAll(actual);
            eq(null, tail(applied, index, catalog));
        }
    }

    public static void main(String[] args) {
        missedDelta();
        cachePolicy();
        commercials();
        voice();
        disconnect();
        reconnect();
        boundaries();
        System.out.println("PASS catalog sync: missed delta, cache limits, commercials, capsule state, offline, reconnect, boundaries");
        randomChecks();
        System.out.println("PASS 5000 deterministic catalog/queue scenarios (seed 461260)");
    }
}
