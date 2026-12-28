package io.floci.core.xml;

import org.junit.jupiter.api.Test;

import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class XmlBuilderTest {

    private static String forbiddenIndexes(String s) {
        return IntStream.range(0, s.length())
                .filter(i -> XmlBuilder.isForbiddenAt(s, i))
                .mapToObj(Integer::toString)
                .reduce((a, b) -> a + "," + b)
                .orElse("");
    }

    @Test
    void isForbiddenAt_allowsTabLineFeedAndCarriageReturn() {
        assertEquals("", forbiddenIndexes("a\tb\nc\rd né \uFFFD"));
    }

    @Test
    void isForbiddenAt_flagsOtherControlCharactersAndTheTwoNoncharacters() {
        assertEquals("1,3,5,7", forbiddenIndexes("a\u0000b\u001bc\uFFFEd\uFFFF"));
    }

    @Test
    void isForbiddenAt_flagsOnlyASurrogateWithoutItsPair() {
        assertEquals("0,2,5", forbiddenIndexes("\uDE00a\uD83D😀\uD83D"));
    }

    @Test
    void cleaned_replacesOnlyWhatXmlCannotCarry() {
        assertEquals("a\uFFFDb\t\n\r😀\uFFFD", XmlBuilder.cleaned("a\u0001b\t\n\r😀\uD83D"));
        assertEquals("plain", XmlBuilder.cleaned("plain"));
        assertNull(XmlBuilder.cleaned(null));
    }

    @Test
    void buildSimpleElement() {
        String xml = new XmlBuilder()
                .start("Root")
                .elem("Name", "hello")
                .end("Root")
                .build();
        assertEquals("<Root><Name>hello</Name></Root>", xml);
    }

    @Test
    void startWithXmlns() {
        String xml = new XmlBuilder()
                .start("Listing", "http://example.com/ns")
                .end("Listing")
                .build();
        assertTrue(xml.contains("xmlns=\"http://example.com/ns\""));
    }

    @Test
    void elemNullValueIsSkipped() {
        String xml = new XmlBuilder()
                .start("R")
                .elem("Present", "yes")
                .elem("Missing", (String) null)
                .end("R")
                .build();
        assertFalse(xml.contains("Missing"));
        assertTrue(xml.contains("<Present>yes</Present>"));
    }

    @Test
    void elemLong() {
        String xml = new XmlBuilder().elem("Size", 1024L).build();
        assertEquals("<Size>1024</Size>", xml);
    }

    @Test
    void elemBoolean() {
        String xml = new XmlBuilder().elem("Truncated", false).build();
        assertEquals("<Truncated>false</Truncated>", xml);
    }

    @Test
    void rawFragment() {
        String xml = new XmlBuilder()
                .start("R")
                .raw("<Inner>x</Inner>")
                .end("R")
                .build();
        assertEquals("<R><Inner>x</Inner></R>", xml);
    }

    @Test
    void rawNullIsIgnored() {
        String xml = new XmlBuilder().raw(null).build();
        assertEquals("", xml);
    }

    @Test
    void escapeAmpersand() {
        assertEquals("a&amp;b", XmlBuilder.escape("a&b"));
    }

    @Test
    void escapeLessThan() {
        assertEquals("a&lt;b", XmlBuilder.escape("a<b"));
    }

    @Test
    void escapeGreaterThan() {
        assertEquals("a&gt;b", XmlBuilder.escape("a>b"));
    }

    @Test
    void escapeDoubleQuote() {
        assertEquals("a&quot;b", XmlBuilder.escape("a\"b"));
    }

    @Test
    void escapeSingleQuote() {
        assertEquals("a&apos;b", XmlBuilder.escape("a'b"));
    }

    @Test
    void escapeNoSpecialCharsReturnsOriginal() {
        String s = "hello world 123";
        assertSame(s, XmlBuilder.escape(s));
    }

    @Test
    void escapeNullReturnsEmpty() {
        assertEquals("", XmlBuilder.escape(null));
    }

    @Test
    void escapeEmptyReturnsEmpty() {
        assertEquals("", XmlBuilder.escape(""));
    }

    @Test
    void escapeMixedSpecialChars() {
        assertEquals("&lt;a&gt;&amp;&quot;b&apos;", XmlBuilder.escape("<a>&\"b'"));
    }

    @Test
    void elemEscapesValue() {
        String xml = new XmlBuilder().elem("Key", "a&b<c>d").build();
        assertEquals("<Key>a&amp;b&lt;c&gt;d</Key>", xml);
    }

    @Test
    void escapeKeepsACarriageReturnFromBeingReadBackAsALineFeed() {
        assertEquals("a&#13;\nb", XmlBuilder.escape("a\r\nb"));
        assertEquals("<Key>a&#13;b</Key>", new XmlBuilder().elem("Key", "a\rb").build());
    }

    @Test
    void startAttrAndSelfCloseEscapeTheirValues() {
        String xml = new XmlBuilder()
                .startAttr("address", "name", "a&b", "kind", "x\"y")
                .selfClose("queue", "name", "<q>")
                .selfClose("multicast")
                .end("address")
                .build();
        assertEquals("<address name=\"a&amp;b\" kind=\"x&quot;y\"><queue name=\"&lt;q&gt;\"/><multicast/></address>", xml);
    }

    @Test
    void toStringIsTheDocument() {
        assertEquals("<Size>1</Size>", new XmlBuilder(32).elem("Size", 1).toString());
    }
}
