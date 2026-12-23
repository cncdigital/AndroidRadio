package mx.sntss1puebla.credenciales;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/** Pure operations on the part of the queue AFTER the playing item. */
final class RadioQueueOrder {
    private RadioQueueOrder() {}

    // RadioPriority returns one entry per ID. A restored queue can contain duplicates.
    // Leave duplicate occurrences in their own slots; only permute the first occurrences.
    static <T> List<T> rankedTail(List<T> tail, List<T> ranked,
                                  Function<T, String> id, boolean explicitShuffle) {
        Map<String, T> unique = new LinkedHashMap<>();
        List<Integer> slots = new ArrayList<>();
        for (int i = 0; i < tail.size(); i++) {
            T item = tail.get(i);
            String key = id.apply(item);
            if (key.startsWith("song:") && unique.putIfAbsent(key, item) == null) {
                slots.add(i);
            }
        }
        if (slots.size() < 2) return tail;
        List<T> music = new ArrayList<>();
        for (T item : ranked) {
            T original = unique.remove(id.apply(item));
            if (original != null) music.add(original);
        }
        if (!unique.isEmpty()) return tail; // Never drop a pending item on a stale ranking.
        boolean same = true;
        for (int i = 0; i < slots.size(); i++) {
            if (tail.get(slots.get(i)) != music.get(i)) {
                same = false;
                break;
            }
        }
        if (same && !explicitShuffle) return tail;
        if (same) music.add(music.remove(0));
        List<T> result = new ArrayList<>(tail);
        for (int i = 0; i < slots.size(); i++) result.set(slots.get(i), music.get(i));
        return result;
    }

    // A periodic refresh must not append the entire listening history.
    // Retain the user's order, replace changed metadata and keep non-music entries.
    static <T> List<T> refreshedTail(List<T> queue, int current, List<T> catalog,
                                     Set<String> arrivals, Function<T, String> id) {
        if (current < 0 || current >= queue.size()) throw new IllegalArgumentException("current");
        Map<String, T> remaining = new LinkedHashMap<>();
        for (T item : catalog) {
            String key = id.apply(item);
            if (key.startsWith("song:")) remaining.putIfAbsent(key, item);
        }
        for (int i = 0; i <= current; i++) remaining.remove(id.apply(queue.get(i)));
        List<T> result = new ArrayList<>();
        for (int i = current + 1; i < queue.size(); i++) {
            T item = queue.get(i);
            String key = id.apply(item);
            if (!key.startsWith("song:")) {
                result.add(item);
            } else {
                T updated = remaining.remove(key);
                if (updated != null) result.add(updated);
            }
        }
        // Prioritize new uploads in their weighted order without moving pending ads.
        List<T> fresh = new ArrayList<>();
        for (Map.Entry<String, T> entry : remaining.entrySet()) {
            if (arrivals.contains(entry.getKey())) fresh.add(entry.getValue());
        }
        if (!fresh.isEmpty()) {
            for (T item : fresh) remaining.remove(id.apply(item));
            for (T item : result) if (id.apply(item).startsWith("song:")) fresh.add(item);
            int slot = 0;
            for (int i = 0; i < result.size(); i++) {
                if (id.apply(result.get(i)).startsWith("song:")) result.set(i, fresh.get(slot++));
            }
            result.addAll(fresh.subList(slot, fresh.size()));
        }
        result.addAll(remaining.values());
        return result;
    }
}
