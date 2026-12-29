package mx.sntss1puebla.credenciales;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Function;

/** No Player references. The caller supplies one live timeline on the application thread. */
final class RadioCatalogSync {
    private RadioCatalogSync() {}

    // null means no write. An empty replacement, by contrast, removes a retired tail.
    static <T> List<T> changedTail(List<T> queue, int current, List<T> catalog,
                                   Function<T, String> id, Function<List<T>, List<T>> order) {
        if (current < 0 || current >= queue.size() || catalog.isEmpty()) return null;
        String live = id.apply(queue.get(current));
        boolean commercial = live.startsWith("commercial:");
        if (!commercial && !live.startsWith("song:")) return null;

        List<T> old = queue.subList(current + 1, queue.size());
        List<T> next = RadioQueueOrder.refreshedTail(queue, current, catalog, Collections.emptySet(), id);
        if (old.equals(next)) return null;

        // Catalog deltas alone lose arrivals when a previous refresh could not edit the queue.
        Set<String> queued = new HashSet<>();
        for (T item : queue) queued.add(id.apply(item));
        boolean inserted = false;
        for (T item : next) {
            if (!queued.contains(id.apply(item))) {
                inserted = true;
                break;
            }
        }
        if (!inserted) return next;

        // The service entered the next song before inserting the ad. Its capsule slot
        // belongs to that song. Pin it only while it remains available.
        int fixed = commercial && !old.isEmpty() && !next.isEmpty()
                && id.apply(old.get(0)).startsWith("song:")
                && id.apply(old.get(0)).equals(id.apply(next.get(0))) ? 1 : 0;
        List<T> movable = next.subList(fixed, next.size());
        List<T> music = new ArrayList<>();
        for (T item : movable) if (id.apply(item).startsWith("song:")) music.add(item);
        if (music.size() > 1) {
            List<T> ranked = RadioQueueOrder.rankedTail(movable, order.apply(music), id, false);
            if (ranked != movable) {
                next = new ArrayList<>(next.subList(0, fixed));
                next.addAll(ranked);
            }
        }
        return next;
    }

    // A failed GET on an otherwise validated network must not roll back a live catalog.
    // An offline projection intentionally contains only complete local audio.
    static boolean accept(boolean hasSongs, boolean fresh, boolean offline, boolean warm) {
        return hasSongs && (fresh || offline || !warm);
    }

    /** Guard with the same lock as the single in-flight request. */
    static final class Reconnect {
        private boolean validated;
        private boolean pending;

        Reconnect(boolean initiallyValidated) { validated = initiallyValidated; }

        boolean networkChanged(boolean nowValidated, boolean busy) {
            if (validated == nowValidated) return false;
            validated = nowValidated;
            pending = nowValidated && busy;
            return nowValidated && !busy;
        }

        boolean onRequestFinished() {
            boolean retry = pending;
            pending = false;
            return retry;
        }
    }
}
