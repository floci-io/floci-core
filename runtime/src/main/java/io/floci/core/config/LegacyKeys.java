package io.floci.core.config;

import io.floci.core.identity.EmulatorIdentities;
import io.floci.core.identity.EmulatorIdentity;
import org.jboss.logging.Logger;

import java.io.Serial;
import java.io.Serializable;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The legacy keys one emulator accepts, as full names under its prefix: {@link LegacyKey#SHARED} and the emulator's
 * own rows.
 */
final class LegacyKeys implements Serializable {

    @Serial
    private static final long serialVersionUID = 1L;

    private static final Logger LOG = Logger.getLogger(LegacyKeys.class);

    /** Legacy keys already warned about in this JVM, so each is reported once. */
    private static final Set<String> WARNED = ConcurrentHashMap.newKeySet();

    private static final LegacyKeys NONE = new LegacyKeys("", List.of());

    private final String prefix;
    private final List<LegacyKey> rows;

    private LegacyKeys(String prefix, List<LegacyKey> rows) {
        this.prefix = prefix;
        this.rows = List.copyOf(rows);
    }

    /** The rows of {@code identity}'s emulator. */
    static LegacyKeys of(EmulatorIdentity identity) {
        List<LegacyKey> rows = new ArrayList<>(LegacyKey.SHARED);
        rows.addAll(identity.legacyKeys());
        return new LegacyKeys(identity.configPrefix() + ".", rows);
    }

    /**
     * The rows of the running emulator, or none when the application lists no identity: the build already fails
     * then, and a configuration lookup is no place to fail again.
     */
    static LegacyKeys current() {
        try {
            return of(EmulatorIdentities.current());
        } catch (IllegalStateException noIdentity) {
            return NONE;
        }
    }

    /** A legacy key that can answer {@code name}, a full canonical name, and the row that maps it. */
    record Match(String legacyName, String canonicalName, LegacyKey row) {
    }

    /** The legacy keys that can answer the canonical key {@code name}, in the order the rows were declared. */
    List<Match> legacyFor(String name) {
        if (rows.isEmpty() || !name.startsWith(prefix)) {
            return List.of();
        }
        String relative = name.substring(prefix.length());
        List<Match> matches = new ArrayList<>();
        for (LegacyKey row : rows) {
            row.legacyFor(relative).ifPresent(legacy -> matches.add(new Match(prefix + legacy, name, row)));
        }
        return matches;
    }

    /** The canonical name for {@code name} when it is a legacy key, else empty. */
    Optional<String> canonicalFor(String name) {
        if (rows.isEmpty() || !name.startsWith(prefix)) {
            return Optional.empty();
        }
        String relative = name.substring(prefix.length());
        for (LegacyKey row : rows) {
            Optional<String> canonical = row.canonicalFor(relative);
            if (canonical.isPresent()) {
                return Optional.of(prefix + canonical.get());
            }
        }
        return Optional.empty();
    }

    /** Reports, once per key in this JVM, that {@code match}'s legacy key was used. */
    static void warnOnce(Match match) {
        if (WARNED.add(match.legacyName())) {
            LOG.warnf("Config key %s is deprecated; use %s instead", match.legacyName(), match.canonicalName());
        }
    }

    /** Whether {@code legacyName} was reported, for tests. */
    static boolean warned(String legacyName) {
        return WARNED.contains(legacyName);
    }

    /** Forgets which keys were reported, for tests. */
    static void resetWarnings() {
        WARNED.clear();
    }
}
