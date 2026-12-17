package dev.stash.api.actions;

import dev.stash.storage.ObjectMeta;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

class ListPageTest {

    private static final List<ObjectMeta> KEYS = Stream.of(
                    "a.txt", "cats/kit.jpg", "cats/tom.jpg", "cats/young/bob.jpg", "dogs/rex.jpg", "z.txt")
            .map(key -> new ObjectMeta(key, 1, "etag", "text/plain", Instant.EPOCH, "data-x", 0, 4, 2, 1 << 20))
            .toList();

    private static List<String> keys(ListPage page) {
        return page.objects().stream().map(ObjectMeta::key).toList();
    }

    @Test
    void withoutDelimiterEveryKeyIsListed() {
        ListPage page = ListPage.of(KEYS, "", "", "", 1000);
        assertEquals(6, page.objects().size());
        assertEquals(List.of(), page.commonPrefixes());
        assertFalse(page.truncated());
    }

    @Test
    void delimiterGroupsKeysIntoFolders() {
        ListPage page = ListPage.of(KEYS, "", "/", "", 1000);
        assertEquals(List.of("a.txt", "z.txt"), keys(page));
        assertEquals(List.of("cats/", "dogs/"), page.commonPrefixes());
    }

    @Test
    void prefixOpensOneFolder() {
        List<ObjectMeta> cats = KEYS.stream().filter(m -> m.key().startsWith("cats/")).toList();
        ListPage page = ListPage.of(cats, "cats/", "/", "", 1000);
        assertEquals(List.of("cats/kit.jpg", "cats/tom.jpg"), keys(page));
        assertEquals(List.of("cats/young/"), page.commonPrefixes());
    }

    @Test
    void pagesFollowEachOtherWithoutGapsOrRepeats() {
        // Page size 1 with folders: a folder must be returned once, even though it holds several keys.
        List<String> seen = new ArrayList<>();
        String after = "";
        for (int pages = 0; pages < 10; pages++) {
            ListPage page = ListPage.of(KEYS, "", "/", after, 1);
            seen.addAll(keys(page));
            seen.addAll(page.commonPrefixes());
            if (!page.truncated()) {
                break;
            }
            after = page.nextMarker();
        }
        assertEquals(List.of("a.txt", "cats/", "dogs/", "z.txt"), seen);
    }

    @Test
    void lastFullPageIsNotTruncated() {
        ListPage page = ListPage.of(KEYS, "", "/", "", 4);
        assertFalse(page.truncated());
        assertNull(page.nextMarker());
    }

    @Test
    void zeroMaxKeysReturnsNothing() {
        ListPage page = ListPage.of(KEYS, "", "", "", 0);
        assertEquals(List.of(), page.objects());
        assertTrue(page.truncated());
    }
}
