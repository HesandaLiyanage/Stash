package dev.stash.api.actions;

import dev.stash.storage.LocalStore;
import dev.stash.storage.ObjectMeta;

import java.util.ArrayList;
import java.util.List;

/**
 * One page of a ListObjectsV2 reply, cut from the full sorted key list.
 *
 * <p>Folders: with delimiter "/", the keys "cats/tom.jpg" and "cats/kit.jpg" are not listed one by one but
 * collapse into one common prefix "cats/". S3 has no folders; this grouping is how clients show them.
 *
 * <p>Paging: a page holds at most maxKeys entries (objects + common prefixes). {@code nextMarker} is the last
 * entry on the page; the next request continues after it.
 *
 * @param nextMarker last key or common prefix on this page when truncated, otherwise null
 */
public record ListPage(List<ObjectMeta> objects, List<String> commonPrefixes, boolean truncated,
                       String nextMarker) {

    /**
     * @param sorted    every object whose key starts with {@code prefix}, sorted by key
     * @param delimiter "" for no grouping
     * @param after     only entries after this one are listed ("" = from the start); it is a key or a
     *                  common prefix from the previous page
     */
    public static ListPage of(List<ObjectMeta> sorted, String prefix, String delimiter, String after, int maxKeys) {
        List<ObjectMeta> objects = new ArrayList<>();
        List<String> prefixes = new ArrayList<>();
        String last = null;   // last entry put on the page

        for (ObjectMeta meta : sorted) {
            String key = meta.key();
            String group = commonPrefix(key, prefix, delimiter);
            String entry = group != null ? group : key;

            // Skip what earlier pages already returned. A whole group counts as returned once its prefix was.
            if (!after.isEmpty() && (entry.equals(after) || LocalStore.compareUtf8(key, after) <= 0)) {
                continue;
            }
            if (entry.equals(last)) {
                continue;   // another key in the group just added (keys are sorted, so a group is contiguous)
            }
            if (objects.size() + prefixes.size() == maxKeys) {
                return new ListPage(objects, prefixes, true, last);
            }
            if (group != null) {
                prefixes.add(group);
            } else {
                objects.add(meta);
            }
            last = entry;
        }
        return new ListPage(objects, prefixes, false, null);
    }

    /** "cats/" for key "cats/tom.jpg" with prefix "" and delimiter "/"; null if the key is not grouped. */
    private static String commonPrefix(String key, String prefix, String delimiter) {
        if (delimiter.isEmpty()) {
            return null;
        }
        int at = key.indexOf(delimiter, prefix.length());
        return at < 0 ? null : key.substring(0, at + delimiter.length());
    }
}
