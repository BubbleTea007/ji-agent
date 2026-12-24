package io.github.bubbletea007.ji.ai;

import java.util.Base64;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Typed content blocks carried inside {@link Message}s (100% serialization-annotation free).
 *
 * <p>Evolution contract: new block kinds arrive as new {@code permits} subtypes; existing record
 * components are frozen; exhaustive switches must keep a {@code default} branch.
 */
public sealed interface Content
        permits Content.Text, Content.Thinking, Content.Image, Content.Document, Content.ToolCall {

    record Text(String text) implements Content {
        public Text {
            text = text == null ? "" : text;
        }
    }

    record Thinking(String thinking, String signature, boolean redacted) implements Content {
        public Thinking {
            thinking = thinking == null ? "" : thinking;
        }

        public Thinking(String thinking) {
            this(thinking, null, false);
        }
    }

    record Image(String data, String mimeType) implements Content {
        public Image {
            Objects.requireNonNull(data, "data");
            Objects.requireNonNull(mimeType, "mimeType");
        }

        /** Returns {@code true} when {@link #data()} is a remote URL ({@code http/https/gs}) rather than inline base64. */
        public boolean isUrl() {
            return Content.isRemoteUrl(data);
        }
    }

    /**
     * Native document attachment (such as {@code application/pdf}) carried inline as base64 or as
     * a remote URL ({@code http/https/gs}).
     */
    record Document(String data, String mimeType, String filename) implements Content {
        public Document {
            Objects.requireNonNull(data, "data");
            mimeType = mimeType == null ? "" : mimeType;
            filename = filename == null ? "" : filename;
        }

        public Document(String data, String mimeType) {
            this(data, mimeType, "");
        }

        /** Returns {@code true} when {@link #data()} is a remote URL ({@code http/https/gs}) rather than inline base64. */
        public boolean isUrl() {
            return Content.isRemoteUrl(data);
        }
    }

    record ToolCall(String id, String name, Map<String, Object> arguments) implements Content {
        public ToolCall {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(name, "name");
            arguments = JsonCodec.deepCopyMap(arguments);
        }
    }

    static Text text(String v) {
        return new Text(v);
    }

    static Thinking thinking(String v) {
        return new Thinking(v);
    }

    /** Creates an inline image from raw bytes, auto-detecting PNG/JPEG/GIF/WebP MIME type from magic bytes. */
    static Image image(byte[] bytes) {
        Objects.requireNonNull(bytes, "bytes");
        String mime = detectImageMime(bytes);
        if (mime == null) {
            throw new IllegalArgumentException("Cannot detect image MIME type from bytes; pass mimeType explicitly");
        }
        return new Image(Base64.getEncoder().encodeToString(bytes), mime);
    }

    /** Creates an inline image from raw bytes with an explicit MIME type. */
    static Image image(byte[] bytes, String mimeType) {
        Objects.requireNonNull(bytes, "bytes");
        return new Image(Base64.getEncoder().encodeToString(bytes), mimeType);
    }

    /**
     * Creates an image from a remote URL ({@code http/https/gs}), {@code data:} URI, or raw base64
     * string, auto-detecting its MIME type when possible.
     */
    static Image image(String source) {
        Objects.requireNonNull(source, "source");
        String dataUriMime = extractDataUriMime(source);
        if (dataUriMime != null) return new Image(source, dataUriMime);
        if (isRemoteUrl(source)) {
            String inferred = inferImageMimeFromPath(source);
            return new Image(source, inferred == null ? "" : inferred);
        }
        String mime = detectImageMime(decodePrefix(source));
        if (mime == null) {
            throw new IllegalArgumentException("Cannot detect image MIME type from source; pass mimeType explicitly");
        }
        return new Image(source, mime);
    }

    /** Creates an image from a remote URL, {@code data:} URI, or raw base64 string with an explicit MIME type. */
    static Image image(String source, String mimeType) {
        return new Image(source, mimeType);
    }

    /** Creates a PDF document from raw bytes. */
    static Document pdf(byte[] bytes) {
        return pdf(bytes, "");
    }

    /** Creates a PDF document from raw bytes with a filename. */
    static Document pdf(byte[] bytes, String filename) {
        Objects.requireNonNull(bytes, "bytes");
        return new Document(Base64.getEncoder().encodeToString(bytes), "application/pdf", filename);
    }

    /** Creates a PDF document from a remote URL, {@code data:} URI, or raw base64 string. */
    static Document pdf(String source) {
        Objects.requireNonNull(source, "source");
        String filename = isRemoteUrl(source) ? extractUrlFilename(source) : "";
        return new Document(source, "application/pdf", filename);
    }

    /** Creates a PDF document from a remote URL, {@code data:} URI, or raw base64 string with a filename. */
    static Document pdf(String source, String filename) {
        return new Document(source, "application/pdf", filename);
    }

    /** Creates a document from raw bytes, auto-detecting MIME type from magic bytes or filename extension. */
    static Document document(byte[] bytes, String filename) {
        Objects.requireNonNull(bytes, "bytes");
        String mime = detectDocumentMime(bytes, filename);
        if (mime == null) {
            throw new IllegalArgumentException(
                    "Cannot detect document MIME type for '" + filename + "'; pass mimeType explicitly");
        }
        return new Document(Base64.getEncoder().encodeToString(bytes), mime, filename);
    }

    /** Creates a document from raw bytes with an explicit MIME type and filename. */
    static Document document(byte[] bytes, String mimeType, String filename) {
        Objects.requireNonNull(bytes, "bytes");
        return new Document(Base64.getEncoder().encodeToString(bytes), mimeType, filename);
    }

    /**
     * Creates a document from a remote URL, {@code data:} URI, or raw base64 string, auto-detecting
     * MIME type from {@code data:} header, magic bytes, or filename/URL extension.
     */
    static Document document(String source, String filename) {
        Objects.requireNonNull(source, "source");
        String effectiveName = (filename == null || filename.isBlank()) && isRemoteUrl(source)
                ? extractUrlFilename(source)
                : (filename == null ? "" : filename);
        String mime = extractDataUriMime(source);
        if (mime == null) {
            byte[] prefix = isRemoteUrl(source) ? null : decodePrefix(source);
            mime = detectDocumentMime(prefix, effectiveName.isBlank() ? source : effectiveName);
        }
        if (mime == null) {
            throw new IllegalArgumentException("Cannot detect document MIME type; pass mimeType explicitly");
        }
        return new Document(source, mime, effectiveName);
    }

    /** Creates a document from a remote URL, {@code data:} URI, or raw base64 string with an explicit MIME type. */
    static Document document(String source, String mimeType, String filename) {
        return new Document(source, mimeType, filename);
    }

    static ToolCall toolCall(String id, String name, Map<String, Object> args) {
        return new ToolCall(id, name, args);
    }

    private static boolean isRemoteUrl(String value) {
        if (value == null) return false;
        String lower = value.toLowerCase(Locale.ROOT);
        return lower.startsWith("https://") || lower.startsWith("http://") || lower.startsWith("gs://");
    }

    private static String extractDataUriMime(String source) {
        if (!source.regionMatches(true, 0, "data:", 0, 5)) return null;
        int semi = source.indexOf(';', 5);
        int comma = source.indexOf(',', 5);
        int end = (semi > 5 && (comma < 0 || semi < comma)) ? semi : comma;
        if (end <= 5) return null;
        String mime = source.substring(5, end).trim();
        return mime.isEmpty() ? null : mime;
    }

    private static byte[] decodePrefix(String base64) {
        if (base64 == null || base64.isEmpty()) return null;
        StringBuilder cleaned = new StringBuilder(16);
        for (int i = 0; i < base64.length() && cleaned.length() < 16; i++) {
            char c = base64.charAt(i);
            if (!Character.isWhitespace(c)) cleaned.append(c);
        }
        int aligned = (cleaned.length() / 4) * 4;
        if (aligned < 4) return null;
        try {
            return Base64.getDecoder().decode(cleaned.substring(0, aligned));
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    private static String detectImageMime(byte[] bytes) {
        if (bytes == null || bytes.length < 3) return null;
        if (bytes.length >= 4 && bytes[0] == (byte) 0x89 && bytes[1] == 'P' && bytes[2] == 'N' && bytes[3] == 'G') {
            return "image/png";
        }
        if (bytes[0] == (byte) 0xFF && bytes[1] == (byte) 0xD8 && bytes[2] == (byte) 0xFF) {
            return "image/jpeg";
        }
        if (bytes.length >= 4 && bytes[0] == 'G' && bytes[1] == 'I' && bytes[2] == 'F' && bytes[3] == '8') {
            return "image/gif";
        }
        if (bytes.length >= 12
                && bytes[0] == 'R'
                && bytes[1] == 'I'
                && bytes[2] == 'F'
                && bytes[3] == 'F'
                && bytes[8] == 'W'
                && bytes[9] == 'E'
                && bytes[10] == 'B'
                && bytes[11] == 'P') {
            return "image/webp";
        }
        return null;
    }

    private static String detectDocumentMime(byte[] bytes, String nameOrUrl) {
        if (bytes != null
                && bytes.length >= 5
                && bytes[0] == '%'
                && bytes[1] == 'P'
                && bytes[2] == 'D'
                && bytes[3] == 'F'
                && bytes[4] == '-') {
            return "application/pdf";
        }
        return inferDocumentMimeFromPath(nameOrUrl);
    }

    private static String inferImageMimeFromPath(String pathOrUrl) {
        return switch (extensionOf(pathOrUrl)) {
            case "png" -> "image/png";
            case "jpg", "jpeg" -> "image/jpeg";
            case "gif" -> "image/gif";
            case "webp" -> "image/webp";
            default -> null;
        };
    }

    private static String inferDocumentMimeFromPath(String pathOrUrl) {
        return switch (extensionOf(pathOrUrl)) {
            case "pdf" -> "application/pdf";
            case "txt" -> "text/plain";
            case "md", "markdown" -> "text/markdown";
            case "csv" -> "text/csv";
            case "html", "htm" -> "text/html";
            case "json" -> "application/json";
            case "xml" -> "application/xml";
            case "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
            case "xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
            default -> null;
        };
    }

    private static String extensionOf(String pathOrUrl) {
        if (pathOrUrl == null || pathOrUrl.isBlank()) return "";
        String clean = stripQueryAndFragment(pathOrUrl);
        int slash = clean.lastIndexOf('/');
        int dot = clean.lastIndexOf('.');
        if (dot <= slash || dot == clean.length() - 1) return "";
        return clean.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    private static String extractUrlFilename(String url) {
        String clean = stripQueryAndFragment(url);
        int slash = clean.lastIndexOf('/');
        if (slash < 0 || slash == clean.length() - 1) return "";
        String candidate = clean.substring(slash + 1);
        return candidate.contains(".") ? candidate : "";
    }

    private static String stripQueryAndFragment(String s) {
        int q = s.indexOf('?');
        int h = s.indexOf('#');
        int cut = (q >= 0 && h >= 0) ? Math.min(q, h) : Math.max(q, h);
        return cut >= 0 ? s.substring(0, cut) : s;
    }
}
