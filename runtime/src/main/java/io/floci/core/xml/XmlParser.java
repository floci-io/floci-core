package io.floci.core.xml;

import org.jboss.logging.Logger;
import org.w3c.dom.Document;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;
import java.io.ByteArrayInputStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Lightweight StAX-based helpers for parsing XML request bodies.
 *
 * <p>Uses {@code javax.xml.stream} (part of the JDK — no extra dependency).
 * Namespace prefixes are ignored so that both plain {@code <Key>} and
 * namespace-qualified {@code <s3:Key>} elements match by local name.
 * Handles whitespace variations and CDATA sections correctly.
 *
 * <p>{@link #childElementNames} and the {@code extract} methods that return text do not report malformed input: they
 * return what they read before the error, which may be nothing. A caller that must refuse a malformed
 * document checks it first, for example with {@link #parseDocumentElementTree}. A group nested in a
 * group of the same name is not supported by the methods that extract groups or pairs.
 */
public final class XmlParser {

    private static final Logger LOG = Logger.getLogger(XmlParser.class);
    private static final XMLInputFactory FACTORY;

    static {
        FACTORY = XMLInputFactory.newInstance();
        FACTORY.setProperty(XMLInputFactory.IS_NAMESPACE_AWARE, true);
        FACTORY.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
        FACTORY.setProperty(XMLInputFactory.SUPPORT_DTD, false);
    }

    private XmlParser() {}

    /**
     * A stream reader over {@code xml} using this class's hardened settings: namespace-aware,
     * with DTDs and external entities disabled.
     *
     * <p>For callers whose parsing goes beyond the extraction helpers here, typically because
     * they read attributes. Reaching for {@link XMLInputFactory} directly means restating the
     * hardening, and a copy that forgets a property is an XXE hole that nothing would catch.
     */
    public static XMLStreamReader newStreamReader(String xml) throws XMLStreamException {
        return FACTORY.createXMLStreamReader(new StringReader(xml));
    }

    /**
     * Parses XML into a namespace-aware DOM document with external entities and
     * DTD processing disabled. DOM is required by the JDK XML-DSig API.
     */
    public static Document parseDocument(String xml) throws Exception {
        return parseDocument(xml.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * As above, parsing the original raw bytes directly rather than a {@link String} already
     * decoded as UTF-8: letting the parser itself read {@code xml}'s own bytes is what lets it
     * honor a declared non-UTF-8 {@code encoding} in the XML prolog, or a UTF-16 byte-order mark,
     * the way the XML spec requires. Pre-decoding as UTF-8 before this point (the {@link
     * #parseDocument(String)} overload's own contract, left unchanged for its existing callers)
     * would silently corrupt or fail to parse a document that declares a different encoding.
     */
    public static Document parseDocument(byte[] xml) throws Exception {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setNamespaceAware(true);
        factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
        factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
        factory.setXIncludeAware(false);
        factory.setExpandEntityReferences(false);
        return factory.newDocumentBuilder().parse(new ByteArrayInputStream(xml));
    }

    /**
     * Reads the text content of the current element if it is a leaf (contains only text).
     * If the element contains nested child elements, the entire subtree is skipped
     * and {@code null} is returned.
     *
     * <p>After this method returns, the reader is positioned on the END_ELEMENT
     * of the element that was open when the method was called.
     */
    public static String readLeafText(XMLStreamReader r) throws XMLStreamException {
        StringBuilder sb = new StringBuilder();
        while (r.hasNext()) {
            int event = r.next();
            if (event == XMLStreamConstants.CHARACTERS || event == XMLStreamConstants.CDATA) {
                sb.append(r.getText());
            } else if (event == XMLStreamConstants.START_ELEMENT) {
                // Not a leaf — skip the child subtree, then continue
                // consuming until we reach our own END_ELEMENT.
                // depth starts at 2: 1 for ourselves (the element readLeafText
                // was called for) + 1 for the child START we just saw.
                int depth = 2;
                while (r.hasNext()) {
                    int e = r.next();
                    if (e == XMLStreamConstants.START_ELEMENT) depth++;
                    else if (e == XMLStreamConstants.END_ELEMENT) {
                        if (--depth == 0) break;
                    }
                }
                return null;
            } else if (event == XMLStreamConstants.END_ELEMENT) {
                break;
            }
        }
        return sb.toString();
    }

    /**
     * Returns the local name of the document's root element, parsing the whole body —
     * so trailing garbage or any well-formedness error yields {@code null}.
     *
     * <pre>{@code
     * boolean valid = "Configuration".equals(XmlParser.rootElementName(body));
     * }</pre>
     */
    public static String rootElementName(String xml) {
        if (xml == null || xml.isEmpty()) {
            return null;
        }
        String root = null;
        try {
            XMLStreamReader r = FACTORY.createXMLStreamReader(new StringReader(xml));
            while (r.hasNext()) {
                if (r.next() == XMLStreamConstants.START_ELEMENT && root == null) {
                    root = r.getLocalName();
                }
            }
            r.close();
        } catch (Exception e) {
            LOG.debugv("Ignoring malformed XML during parse: {0}", e.getMessage());
            return null;
        }
        return root;
    }

    /**
     * The text of every element at each of {@code paths}, in document order. A path names elements by their local
     * names below the root element, joined by dots ({@code ChangeBatch.Changes.Change.Action}), so an element of the
     * same name elsewhere is not read. Null when the body is empty or does not parse, or when an element at a path
     * holds elements rather than text, which a handler reading it with {@link XMLStreamReader#getElementText}
     * refuses too.
     */
    public static Map<String, List<String>> valuesAt(String xml, Collection<String> paths) {
        if (xml == null || xml.isEmpty()) {
            return null;
        }
        Map<String, List<String>> values = new LinkedHashMap<>();
        List<String> open = new ArrayList<>();
        boolean rootOpen = false;
        try {
            XMLStreamReader r = FACTORY.createXMLStreamReader(new StringReader(xml));
            while (r.hasNext()) {
                int event = r.next();
                if (event == XMLStreamConstants.START_ELEMENT) {
                    if (!rootOpen) {
                        rootOpen = true;
                        continue;
                    }
                    open.add(r.getLocalName());
                    String path = String.join(".", open);
                    if (paths.contains(path)) {
                        values.computeIfAbsent(path, ignored -> new ArrayList<>()).add(r.getElementText());
                        open.removeLast();
                    }
                } else if (event == XMLStreamConstants.END_ELEMENT && !open.isEmpty()) {
                    open.removeLast();
                }
            }
            r.close();
        } catch (Exception e) {
            LOG.debugv("Ignoring malformed XML during parse: {0}", e.getMessage());
            return null;
        }
        return values;
    }

    /**
     * Extracts the text content of every element whose local name matches {@code elementName}.
     *
     * <pre>{@code
     * List<String> keys = XmlParser.extractAll(body, "Key");
     * }</pre>
     */
    public static List<String> extractAll(String xml, String elementName) {
        List<String> result = new ArrayList<>();
        if (xml == null || xml.isEmpty()) {
            return result;
        }
        try {
            XMLStreamReader r = FACTORY.createXMLStreamReader(new StringReader(xml));
            while (r.hasNext()) {
                int event = r.next();
                if (event == XMLStreamConstants.START_ELEMENT
                        && elementName.equals(r.getLocalName())) {
                    result.add(r.getElementText());
                }
            }
            r.close();
        } catch (Exception e) {
            LOG.debugv("Ignoring malformed XML during parse: {0}", e.getMessage());
        }
        return result;
    }

    /**
     * Extracts the text content of the first element matching {@code elementName},
     * or {@code defaultValue} if no such element exists.
     *
     * <pre>{@code
     * String mode = XmlParser.extractFirst(body, "Mode", null);
     * }</pre>
     */
    public static String extractFirst(String xml, String elementName, String defaultValue) {
        List<String> all = extractAll(xml, elementName);
        return all.isEmpty() ? defaultValue : all.get(0);
    }

    /**
     * Returns {@code true} if the document contains at least one element with the given
     * local name whose text is equal to {@code value} (case-sensitive).
     *
     * <pre>{@code
     * boolean quiet = XmlParser.containsValue(body, "Quiet", "true");
     * }</pre>
     */
    public static boolean containsValue(String xml, String elementName, String value) {
        return extractAll(xml, elementName).stream().anyMatch(value::equals);
    }

    /**
     * Extracts sibling key/value pairs from every {@code parentElement} block.
     *
     * <p>Example — parses {@code <Tag><Key>env</Key><Value>prod</Value></Tag>}:
     * <pre>{@code
     * Map<String,String> tags = XmlParser.extractPairs(body, "Tag", "Key", "Value");
     * }</pre>
     *
     * Insertion order is preserved (backed by {@link LinkedHashMap}).
     */
    public static Map<String, String> extractPairs(String xml, String parentElement,
                                                    String keyElement, String valueElement) {
        Map<String, String> result = new LinkedHashMap<>();
        if (xml == null || xml.isEmpty()) {
            return result;
        }
        try {
            XMLStreamReader r = FACTORY.createXMLStreamReader(new StringReader(xml));
            String pendingKey = null;
            boolean inParent = false;
            while (r.hasNext()) {
                int event = r.next();
                if (event == XMLStreamConstants.START_ELEMENT) {
                    String local = r.getLocalName();
                    if (parentElement.equals(local)) {
                        inParent = true;
                        pendingKey = null;
                    } else if (inParent && keyElement.equals(local)) {
                        pendingKey = r.getElementText();
                    } else if (inParent && valueElement.equals(local) && pendingKey != null) {
                        result.put(pendingKey, r.getElementText());
                        pendingKey = null;
                    }
                } else if (event == XMLStreamConstants.END_ELEMENT) {
                    if (parentElement.equals(r.getLocalName())) {
                        inParent = false;
                    }
                }
            }
            r.close();
        } catch (Exception e) {
            LOG.debugv("Ignoring malformed XML during parse: {0}", e.getMessage());
        }
        return result;
    }

    /**
     * Extracts every group of elements nested inside a repeating {@code parentElement},
     * returning each group as a {@code Map<localName, List<text>>}.
     *
     * <p>Allows for repeated child elements with the same name (e.g. multiple {@code <Event>}
     * tags inside a single {@code <Subscription>}).
     */
    public static List<Map<String, List<String>>> extractGroupsMulti(String xml, String parentElement) {
        return extractLeafGroups(xml, parentElement,
                (group, name, text) -> group.computeIfAbsent(name, k -> new ArrayList<>()).add(text));
    }

    /**
     * Extracts every group of elements nested inside a repeating {@code parentElement},
     * returning each group as a {@code Map<localName, text>}.
     *
     * <p>Useful for repeated blocks that contain multiple fields:
     * <pre>{@code
     * List<Map<String,String>> rules = XmlParser.extractGroups(body, "Rule");
     * // rules.get(0).get("Name") → "images"
     * }</pre>
     */
    public static List<Map<String, String>> extractGroups(String xml, String parentElement) {
        return extractLeafGroups(xml, parentElement, Map::put);
    }

    private static <T> List<Map<String, T>> extractLeafGroups(
            String xml, String parentElement, LeafCollector<T> leafCollector) {
        List<Map<String, T>> result = new ArrayList<>();
        if (xml == null || xml.isEmpty()) {
            return result;
        }
        try {
            XMLStreamReader r = FACTORY.createXMLStreamReader(new StringReader(xml));
            Map<String, T> current = null;
            int depth = 0;
            while (r.hasNext()) {
                int event = r.next();
                if (event == XMLStreamConstants.START_ELEMENT) {
                    String local = r.getLocalName();
                    if (parentElement.equals(local)) {
                        current = new LinkedHashMap<>();
                        depth = 1;
                    } else if (current != null && depth == 1) {
                        String text = readLeafText(r);
                        if (text != null) {
                            leafCollector.add(current, local, text);
                        }
                    } else if (current != null) {
                        depth++;
                    }
                } else if (event == XMLStreamConstants.END_ELEMENT) {
                    if (current != null && parentElement.equals(r.getLocalName())) {
                        result.add(current);
                        current = null;
                        depth = 0;
                    } else if (current != null) {
                        depth--;
                    }
                }
            }
            r.close();
        } catch (Exception e) {
            LOG.debugv("Ignoring malformed XML during parse: {0}", e.getMessage());
        }
        return result;
    }

    @FunctionalInterface
    private interface LeafCollector<T> {
        void add(Map<String, T> group, String name, String text);
    }

    /**
     * Returns the local names of the direct child elements of the first
     * {@code parentElement}, in document order, or an empty list when the
     * parent is absent. Unlike {@link #extractGroups(String, String)}, children
     * are reported whether they are leaves or containers.
     *
     * <pre>{@code
     * List<String> children = XmlParser.childElementNames(body, "Filters");
     * // <Filters><Rule>...</Rule></Filters> → [Rule]
     * }</pre>
     */
    public static List<String> childElementNames(String xml, String parentElement) {
        List<String> result = new ArrayList<>();
        if (xml == null || xml.isEmpty()) {
            return result;
        }
        try {
            XMLStreamReader r = FACTORY.createXMLStreamReader(new StringReader(xml));
            boolean inParent = false;
            int depth = 0;
            while (r.hasNext()) {
                int event = r.next();
                if (event == XMLStreamConstants.START_ELEMENT) {
                    if (!inParent) {
                        if (parentElement.equals(r.getLocalName())) {
                            inParent = true;
                            depth = 1;
                        }
                    } else {
                        if (depth == 1) {
                            result.add(r.getLocalName());
                        }
                        depth++;
                    }
                } else if (event == XMLStreamConstants.END_ELEMENT && inParent) {
                    depth--;
                    if (depth == 0) {
                        break;
                    }
                }
            }
            r.close();
        } catch (Exception e) {
            LOG.debugv("Ignoring malformed XML during parse: {0}", e.getMessage());
        }
        return result;
    }

    /**
     * Parses the first element with the requested local name into a small immutable element tree.
     *
     * <p>This supports structured XML payloads where the same leaf name appears in multiple
     * nested blocks and the flat extraction helpers would lose that context. Namespace prefixes are
     * ignored, external entities and DTDs remain disabled by the shared factory, and malformed input
     * returns {@code null} after a diagnostic log entry.
     */
    public static XmlElement extractElementTree(String xml, String elementName) {
        if (xml == null || xml.isEmpty()) {
            return null;
        }
        try {
            XMLStreamReader r = FACTORY.createXMLStreamReader(new StringReader(xml));
            while (r.hasNext()) {
                int event = r.next();
                if (event == XMLStreamConstants.START_ELEMENT
                        && elementName.equals(r.getLocalName())) {
                    XmlElement result = readElementTree(r);
                    r.close();
                    return result;
                }
            }
            r.close();
        } catch (Exception e) {
            LOG.debugv("Ignoring malformed XML during structured parse: {0}", e.getMessage());
        }
        return null;
    }

    /**
     * Parses a whole document into its document element's tree, or returns {@code null} when the
     * document is empty or not well-formed anywhere, after its document element included.
     *
     * <p>For a stored document whose every part has effect, where {@link #extractElementTree}
     * would return a complete element followed by content that never parsed.
     */
    public static XmlElement parseDocumentElementTree(String xml) {
        return parseDocumentElementTree(xml, FACTORY);
    }

    /** {@link #parseDocumentElementTree(String)} with the parser of {@code factory}. */
    static XmlElement parseDocumentElementTree(String xml, XMLInputFactory factory) {
        if (xml == null || xml.isEmpty()) {
            return null;
        }
        try {
            XMLStreamReader r = factory.createXMLStreamReader(new StringReader(xml));
            try {
                XmlElement root = null;
                while (r.hasNext()) {
                    int event = r.next();
                    if (root == null && event == XMLStreamConstants.START_ELEMENT) {
                        root = readElementTree(r);
                    }
                }
                return root;
            } finally {
                r.close();
            }
        } catch (XMLStreamException | RuntimeException e) {
            // Woodstox reads an element's text only when asked for it, and reports an error in it unchecked.
            LOG.debugv("Ignoring malformed XML document: {0}", e.getMessage());
            return null;
        }
    }

    private static XmlElement readElementTree(XMLStreamReader r) throws XMLStreamException {
        String name = r.getLocalName();
        // Read here: once the reader moves on, it no longer has them.
        LinkedHashMap<String, String> attributes = new LinkedHashMap<>();
        for (int i = 0; i < r.getAttributeCount(); i++) {
            attributes.putLast(r.getAttributeLocalName(i), r.getAttributeValue(i));
        }
        StringBuilder text = new StringBuilder();
        List<XmlElement> children = new ArrayList<>();
        while (r.hasNext()) {
            int event = r.next();
            if (event == XMLStreamConstants.START_ELEMENT) {
                children.add(readElementTree(r));
            } else if (event == XMLStreamConstants.CHARACTERS
                    || event == XMLStreamConstants.CDATA) {
                text.append(r.getText());
            } else if (event == XMLStreamConstants.END_ELEMENT) {
                String raw = text.toString();
                return new XmlElement(name, raw.trim(), List.copyOf(children), raw,
                        Collections.unmodifiableMap(attributes));
            }
        }
        throw new XMLStreamException("Unexpected end of XML while reading " + name);
    }

    /**
     * A namespace-agnostic XML element used by {@link #extractElementTree(String, String)}.
     * {@code text} is trimmed for enum and number fields; {@code rawText} keeps a free-form
     * value such as a name or comment exactly as the client sent it. {@code attributes} holds the
     * element's attributes by local name, in document order; namespace declarations are not among them,
     * and of two attributes that differ only in their namespace the later one is kept.
     */
    public record XmlElement(String name, String text, List<XmlElement> children, String rawText,
                             Map<String, String> attributes) {
        /** An element without attributes. */
        public XmlElement(String name, String text, List<XmlElement> children, String rawText) {
            this(name, text, children, rawText, Map.of());
        }

        public XmlElement child(String childName) {
            return children.stream()
                    .filter(child -> childName.equals(child.name()))
                    .findFirst()
                    .orElse(null);
        }

        public long count(String childName) {
            return children.stream().filter(child -> childName.equals(child.name())).count();
        }
    }

    /**
     * Extracts key/value pairs from a repeating {@code pairElement} nested at any depth
     * inside each {@code parentElement} group, returning one map per group.
     *
     * <p>The outer list is index-aligned with the result of
     * {@link #extractGroupsMulti(String, String)} for the same {@code parentElement}.
     *
     * <p>Example:
     * <pre>{@code
     * List<Map<String,String>> filters = XmlParser.extractPairsPerGroup(
     *         body, "Configuration", "Rule", "Name", "Value");
     * // filters.get(0) → {prefix=images/, suffix=.jpg}
     * }</pre>
     */
    public static List<Map<String, String>> extractPairsPerGroup(
            String xml, String parentElement,
            String pairElement, String keyElement, String valueElement) {
        List<Map<String, String>> result = new ArrayList<>();
        if (xml == null || xml.isEmpty()) {
            return result;
        }
        try {
            XMLStreamReader r = FACTORY.createXMLStreamReader(new StringReader(xml));
            Map<String, String> current = null;
            boolean inPair = false;
            String pendingKey = null;
            while (r.hasNext()) {
                int event = r.next();
                if (event == XMLStreamConstants.START_ELEMENT) {
                    String local = r.getLocalName();
                    if (parentElement.equals(local)) {
                        current = new LinkedHashMap<>();
                    } else if (current != null && pairElement.equals(local)) {
                        inPair = true;
                        pendingKey = null;
                    } else if (inPair && keyElement.equals(local)) {
                        pendingKey = r.getElementText();
                    } else if (inPair && valueElement.equals(local) && pendingKey != null) {
                        current.put(pendingKey, r.getElementText());
                        pendingKey = null;
                    }
                } else if (event == XMLStreamConstants.END_ELEMENT) {
                    String local = r.getLocalName();
                    if (parentElement.equals(local) && current != null) {
                        result.add(current);
                        current = null;
                    } else if (pairElement.equals(local)) {
                        inPair = false;
                    }
                }
            }
            r.close();
        } catch (Exception e) {
            LOG.debugv("Ignoring malformed XML during parse: {0}", e.getMessage());
        }
        return result;
    }
}
