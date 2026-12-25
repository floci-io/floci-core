package io.floci.core.dns;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DomainNamesTest {

    private static final List<String> SUFFIXES = List.of("localhost.floci.io", "Emulator");

    @Test
    void aSuffixCoversItselfAndEverySubdomain() {
        assertTrue(DomainNames.isWithinAnyIgnoreCase("localhost.floci.io", SUFFIXES));
        assertTrue(DomainNames.isWithinAnyIgnoreCase("bucket.s3.localhost.floci.io", SUFFIXES));
    }

    @Test
    void aSuffixMatchesOnlyOnALabelBoundary() {
        assertFalse(DomainNames.isWithinAnyIgnoreCase("notlocalhost.floci.io", SUFFIXES));
        assertFalse(DomainNames.isWithinAnyIgnoreCase("s3.floci.io", SUFFIXES));
    }

    @Test
    void suffixesIgnoreAsciiCaseOnBothSides() {
        assertTrue(DomainNames.isWithinAnyIgnoreCase("A.LOCALHOST.Floci.io", SUFFIXES));
        assertTrue(DomainNames.isWithinAnyIgnoreCase("a.emulator", SUFFIXES));
    }

    @Test
    void aTrailingDotOnEitherSideIsIgnored() {
        assertTrue(DomainNames.isWithinAnyIgnoreCase("foo.example.com", List.of("example.com.")));
        assertTrue(DomainNames.isWithinAnyIgnoreCase("example.com.", List.of("example.com")));
        assertFalse(DomainNames.isWithinAnyIgnoreCase("foo.example.com", List.of(".", "")));
    }

    @Test
    void isWithinComparesTheNamesAsGiven() {
        assertTrue(DomainNames.isWithin("a.example.com", "example.com"));
        assertFalse(DomainNames.isWithin("a.Example.com", "example.com"));
    }

    @Test
    void asciiLowerCaseLeavesOtherLettersAlone() {
        assertEquals("abc\u0130\u00c9", DomainNames.asciiLowerCase("ABc\u0130\u00c9"));
    }
}
