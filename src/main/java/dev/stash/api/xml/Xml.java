package dev.stash.api.xml;

/** Small helpers for the XML that S3 replies are made of. */
public final class Xml {

    public static final String HEADER = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>";
    public static final String S3_NAMESPACE = "http://s3.amazonaws.com/doc/2006-03-01/";

    private Xml() {
    }

    /** Appends {@code <name>value</name>}, with the value escaped. */
    public static StringBuilder element(StringBuilder out, String name, Object value) {
        return out.append('<').append(name).append('>')
                .append(escape(String.valueOf(value)))
                .append("</").append(name).append('>');
    }

    /** Escapes text so client-supplied values (keys, paths) cannot break the XML. */
    public static String escape(String s) {
        StringBuilder out = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '&' -> out.append("&amp;");
                case '<' -> out.append("&lt;");
                case '>' -> out.append("&gt;");
                case '"' -> out.append("&quot;");
                case '\'' -> out.append("&apos;");
                default -> out.append(c);
            }
        }
        return out.toString();
    }
}
