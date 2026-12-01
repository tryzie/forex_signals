package com.smtbot.config;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NamedNodeMap;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.transform.OutputKeys;
import javax.xml.transform.Transformer;
import javax.xml.transform.TransformerFactory;
import javax.xml.transform.dom.DOMSource;
import javax.xml.transform.stream.StreamResult;
import javax.xml.xpath.XPath;
import javax.xml.xpath.XPathConstants;
import javax.xml.xpath.XPathFactory;
import javax.xml.XMLConstants;
import java.io.File;
import java.io.OutputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;

/**
 * Reads conf.xml. Every element with TYPE="PLAIN" and a non-empty value is
 * encrypted and rewritten as TYPE="ENCRYPTED" on startup. ENCRYPTED values are
 * decrypted only in memory when read.
 */
public final class ConfXMLHandler {

    private static final String PLAIN = "PLAIN";
    private static final String ENCRYPTED = "ENCRYPTED";

    private ConfXMLHandler() {
    }

    /** Parses conf.xml, encrypts PLAIN fields and writes the file back if anything changed. */
    public static Document processAndEncrypt(String confPath) throws Exception {
        File file = new File(confPath);
        Document doc = parser().parse(file);
        doc.getDocumentElement().normalize();

        int changed = encryptNodes(doc.getDocumentElement());
        if (changed > 0) {
            write(doc, file);
            System.out.println("conf.xml: encrypted " + changed + " PLAIN value(s)");
        }
        return doc;
    }

    /**
     * Sets elements (by absolute XPath, e.g. /API/CTRADER/ACCESS_TOKEN) to new values, stored encrypted.
     * A missing element is created under its parent. Used to save refreshed cTrader tokens.
     */
    public static synchronized void updateEncrypted(String confPath, java.util.Map<String, String> values) throws Exception {
        File file = new File(confPath);
        Document doc = parser().parse(file);
        XPath xpath = XPathFactory.newInstance().newXPath();
        for (var e : values.entrySet()) {
            Element el = (Element) xpath.evaluate(e.getKey(), doc, XPathConstants.NODE);
            if (el == null) {
                String path = e.getKey();
                Element parent = (Element) xpath.evaluate(path.substring(0, path.lastIndexOf('/')), doc, XPathConstants.NODE);
                if (parent == null) {
                    throw new IllegalArgumentException("conf.xml has no " + path);
                }
                el = doc.createElement(path.substring(path.lastIndexOf('/') + 1));
                parent.appendChild(el);
            }
            el.setTextContent(AESUtils.encrypt(e.getValue()));
            el.setAttribute("TYPE", ENCRYPTED);
        }
        write(doc, file);
    }

    private static DocumentBuilder parser() throws Exception {
        DocumentBuilderFactory dbf = DocumentBuilderFactory.newInstance();
        dbf.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        dbf.setXIncludeAware(false);
        dbf.setExpandEntityReferences(false);
        return dbf.newDocumentBuilder();
    }

    private static void write(Document doc, File file) throws Exception {
        stripWhitespace(doc.getDocumentElement());
        doc.setXmlStandalone(true);
        TransformerFactory tf = TransformerFactory.newInstance();
        tf.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
        tf.setAttribute(XMLConstants.ACCESS_EXTERNAL_STYLESHEET, "");
        Transformer transformer = tf.newTransformer();
        transformer.setOutputProperty(OutputKeys.ENCODING, "UTF-8");
        transformer.setOutputProperty(OutputKeys.INDENT, "yes");
        transformer.setOutputProperty("{http://xml.apache.org/xslt}indent-amount", "2");
        // Write beside the original and swap it in, so a crash mid-write never leaves a truncated conf.xml
        // (the PLAIN secrets would be lost and the ENCRYPTED ones unreadable).
        Path target = file.toPath().toAbsolutePath();
        Path tmp = Files.createTempFile(target.getParent(), ".conf", ".tmp");
        try {
            try {
                Files.setPosixFilePermissions(tmp, Files.getPosixFilePermissions(target));
            } catch (UnsupportedOperationException ignored) {
                // Windows
            }
            try (OutputStream out = Files.newOutputStream(tmp)) {
                transformer.transform(new DOMSource(doc), new StreamResult(out));
            }
            try {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private static int encryptNodes(Element element) throws Exception {
        int changed = 0;
        Node typeAttr = element.getAttributes().getNamedItem("TYPE");
        if (typeAttr != null && PLAIN.equalsIgnoreCase(typeAttr.getNodeValue())) {
            String plainText = element.getTextContent().trim();
            if (!plainText.isEmpty()) {
                element.setTextContent(AESUtils.encrypt(plainText));
                typeAttr.setNodeValue(ENCRYPTED);
                changed++;
            }
        }
        NodeList children = element.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node child = children.item(i);
            if (child.getNodeType() == Node.ELEMENT_NODE) {
                changed += encryptNodes((Element) child);
            }
        }
        return changed;
    }

    /** Removes whitespace-only text nodes so the re-indented output has no blank lines. */
    private static void stripWhitespace(Node node) {
        NodeList children = node.getChildNodes();
        for (int i = children.getLength() - 1; i >= 0; i--) {
            Node child = children.item(i);
            if (child.getNodeType() == Node.TEXT_NODE && child.getTextContent().isBlank()) {
                node.removeChild(child);
            } else if (child.getNodeType() == Node.ELEMENT_NODE) {
                stripWhitespace(child);
            }
        }
    }

    /** Reads an element or attribute value; decrypts it when TYPE="ENCRYPTED". Null if missing. */
    public static String readValue(Node context, String xpathExpression) throws Exception {
        XPath xpath = XPathFactory.newInstance().newXPath();
        Node node = (Node) xpath.evaluate(xpathExpression, context, XPathConstants.NODE);
        if (node == null) {
            return null;
        }
        String value = node.getTextContent().trim();
        NamedNodeMap attrs = node.getAttributes();
        Node typeAttr = attrs != null ? attrs.getNamedItem("TYPE") : null;
        if (typeAttr != null && ENCRYPTED.equalsIgnoreCase(typeAttr.getNodeValue()) && !value.isEmpty()) {
            try {
                return AESUtils.decrypt(value);
            } catch (Exception e) {
                throw new IllegalStateException("conf.xml: cannot decrypt " + xpathExpression
                        + " (app.key missing or replaced? re-enter the value with TYPE=\"PLAIN\")", e);
            }
        }
        return value;
    }

    public static List<Element> readElements(Node context, String xpathExpression) throws Exception {
        XPath xpath = XPathFactory.newInstance().newXPath();
        NodeList nodes = (NodeList) xpath.evaluate(xpathExpression, context, XPathConstants.NODESET);
        List<Element> out = new ArrayList<>();
        for (int i = 0; i < nodes.getLength(); i++) {
            out.add((Element) nodes.item(i));
        }
        return out;
    }
}
