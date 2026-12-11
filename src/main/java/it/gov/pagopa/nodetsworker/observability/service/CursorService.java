package it.gov.pagopa.nodetsworker.observability.service;

import it.gov.pagopa.nodetsworker.observability.dto.PageDto;
import it.gov.pagopa.nodetsworker.observability.exception.Errors;
import jakarta.enterprise.context.ApplicationScoped;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;

/**
 * Opaque, server-stored pagination cursors with a 5-minute TTL (renewed for each issued cursor),
 * bound to the caller, the normalized query, the page size and the sort. Unbounded lists use
 * {@link #seek keyset pagination}; with {@link #paginate}, for short lists, the first page freezes the
 * sorted result list and its aggregate revision: every following page is served from that snapshot,
 * so live updates between pages cause neither {@code 410} nor duplicated/skipped rows, and
 * {@code snapshotRevision} stays the first page's revision (newer SSE revisions mean "results
 * changed"). An unknown, stale or evicted cursor yields {@code 410 CURSOR_EXPIRED}.
 */
@ApplicationScoped
public class CursorService {

  private static final Pattern CURSOR = Pattern.compile("^[\\w-]{32}$");
  private final SecureRandom random = new SecureRandom();
  private final Map<String, Entry> cursors = new ConcurrentHashMap<>();
  LongSupplier clock = System::currentTimeMillis;
  /** Bounds the snapshots kept in memory; the cursor closest to expiry is evicted first. */
  int maxEntries = 2048;

  public <T> PageDto<T> paginate(List<T> items, Caller caller, String path, Map<String, String> query,
      String effectiveSort, long revision, ObservabilityConfig config) {
    int size = pageSize(query, config);
    String signature = signature(caller, path, query, size, effectiveSort);
    long nowMs = clock.getAsLong();
    Entry entry = resolve(query, signature, nowMs);
    int index = entry == null ? 0 : entry.index;
    long snapshotRevision = entry == null ? revision : entry.revision;

    @SuppressWarnings("unchecked")
    List<T> rows = entry != null ? (List<T>) entry.snapshot : List.copyOf(items);

    String nextCursor = null;
    if (rows.size() > index + size) {
      nextCursor = store(new Entry(signature, index + size,
          nowMs + config.cursorTtlSeconds() * 1000L, snapshotRevision, rows, null), nowMs);
    }
    int toIndex = Math.min(rows.size(), index + size);
    List<T> slice = rows.subList(Math.min(index, rows.size()), toIndex);
    return new PageDto<>(List.copyOf(slice), nextCursor, snapshotRevision);
  }

  /**
   * Keyset pagination: no result list is kept, the cursor stores the sort key of the last row served
   * and every page reads, live, at most {@code pageSize + 1} rows sorting after it. Rows committed or
   * changed between pages are served by a later page when they sort after that key; there are no
   * duplicates and no {@code 410} for live updates. {@code snapshotRevision} stays the first page's.
   *
   * @param fetch reads, in key order, at most {@code limit} rows sorting strictly after the key
   *     ({@code null} = from the start)
   */
  public <T, K> PageDto<T> seek(Caller caller, String path, Map<String, String> query, String effectiveSort,
      LongSupplier revision, ObservabilityConfig config, BiFunction<K, Integer, List<T>> fetch,
      Function<T, K> keyOf) {
    int size = pageSize(query, config);
    String signature = signature(caller, path, query, size, effectiveSort);
    long nowMs = clock.getAsLong();
    Entry entry = resolve(query, signature, nowMs);
    long snapshotRevision = entry == null ? revision.getAsLong() : entry.revision;
    @SuppressWarnings("unchecked")
    K after = entry == null ? null : (K) entry.afterKey;

    List<T> rows = fetch.apply(after, size + 1);
    String nextCursor = null;
    if (rows.size() > size) {
      rows = rows.subList(0, size);
      nextCursor = store(new Entry(signature, 0, nowMs + config.cursorTtlSeconds() * 1000L,
          snapshotRevision, null, keyOf.apply(rows.get(size - 1))), nowMs);
    }
    return new PageDto<>(List.copyOf(rows), nextCursor, snapshotRevision);
  }

  private static int pageSize(Map<String, String> query, ObservabilityConfig config) {
    String pageSizeRaw = query.getOrDefault("pageSize", String.valueOf(config.pageDefaultSize()));
    if (!pageSizeRaw.matches("\\d+")) {
      throw Errors.invalidRequest();
    }
    int size;
    try {
      size = Integer.parseInt(pageSizeRaw);
    } catch (NumberFormatException e) {
      throw Errors.invalidRequest();
    }
    if (size < 1 || size > config.pageMaxSize()) {
      throw Errors.invalidRequest();
    }
    return size;
  }

  private static String signature(Caller caller, String path, Map<String, String> query, int size, String sort) {
    TreeMap<String, String> normalized = new TreeMap<>(query);
    normalized.remove("cursor");
    return caller.id() + "|" + path + "|" + normalized + "|" + size + "|" + sort;
  }

  /** The entry of the request's cursor, or {@code null} for a first page. */
  private Entry resolve(Map<String, String> query, String signature, long nowMs) {
    String cursor = query.get("cursor");
    if (cursor == null) {
      return null;
    }
    if (!CURSOR.matcher(cursor).matches()) {
      throw Errors.invalidRequest("Cursore non valido.");
    }
    Entry entry = cursors.get(cursor);
    if (entry == null || entry.expires <= nowMs) {
      throw Errors.cursorExpired();
    }
    if (!entry.signature.equals(signature)) {
      throw Errors.invalidRequest("Il cursore non appartiene alla ricerca.");
    }
    return entry;
  }

  private String store(Entry entry, long nowMs) {
    String cursor = opaque();
    cursors.put(cursor, entry);
    cursors.entrySet().removeIf(e -> e.getValue().expires <= nowMs);
    while (cursors.size() > maxEntries) {
      cursors.entrySet().stream()
          .min((a, b) -> Long.compare(a.getValue().expires, b.getValue().expires))
          .ifPresent(oldest -> cursors.remove(oldest.getKey()));
    }
    return cursor;
  }

  private String opaque() {
    byte[] bytes = new byte[24];
    random.nextBytes(bytes);
    return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
  }

  private static final class Entry {
    private final String signature;
    private final int index;
    private final long expires;
    private final long revision;
    private final List<?> snapshot;
    private final Object afterKey;

    Entry(String signature, int index, long expires, long revision, List<?> snapshot, Object afterKey) {
      this.signature = signature;
      this.index = index;
      this.expires = expires;
      this.revision = revision;
      this.snapshot = snapshot;
      this.afterKey = afterKey;
    }
  }
}
