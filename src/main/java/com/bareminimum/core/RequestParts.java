package com.bareminimum.core;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Splits the removable parts of a request (cookie pairs, query / form pairs, multipart parts)
 * into segments that keep their exact source text.
 *
 * <p>BareMinimum removes items by dropping whole segments and re-joining the rest, so anything it
 * keeps is byte-for-byte what was in the original request: values are never decoded, re-encoded
 * or normalized. Segments are identified by position, which makes duplicate names unambiguous.
 */
public final class RequestParts {

    // Each pair ends at '&'. A possessive repeat avoids one regex stack frame per pair.
    private static final Pattern LOOKS_URL_ENCODED =
            Pattern.compile("[^\\s&=<>{}\\[\\]\"]+=[^\\s&]*(?:&[^\\s&=]+=[^\\s&]*)*+");

    /**
     * A removable piece of a request.
     *
     * @param name  the item name shown to the user and used when matching by name
     * @param value the item value shown to the user
     * @param raw   the exact source text that is kept or dropped
     */
    public record Segment(String name, String value, String raw) {
    }

    /** A parsed {@code multipart/form-data} body. */
    public record Multipart(String boundary, String lineEnding, List<Segment> parts,
                            String preamble, String closing) {
        public Multipart(String boundary, String lineEnding, List<Segment> parts) {
            this(boundary, lineEnding, parts, "", "--" + boundary + "--" + lineEnding);
        }

        /** Rebuilds the body from the given parts (in order), closing it with the final boundary. */
        public String rebuild(List<Segment> keptParts) {
            StringBuilder sb = new StringBuilder(preamble);
            for (Segment part : keptParts) {
                sb.append("--").append(boundary).append(lineEnding).append(part.raw()).append(lineEnding);
            }
            return sb.append(closing).toString();
        }
    }

    private RequestParts() {
    }

    /**
     * Splits the value of a {@code Cookie} header into its {@code name=value} pairs.
     */
    public static List<Segment> splitCookies(String headerValue) {
        List<Segment> out = new ArrayList<>();
        if (headerValue == null) {
            return out;
        }
        for (String part : headerValue.split(";")) {
            String trimmed = part.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            int eq = trimmed.indexOf('=');
            if (eq > 0) {
                out.add(new Segment(trimmed.substring(0, eq).trim(), trimmed.substring(eq + 1).trim(), trimmed));
            } else {
                out.add(new Segment(trimmed, "", trimmed));
            }
        }
        return out;
    }

    /**
     * Splits a query string or {@code application/x-www-form-urlencoded} body on {@code &}.
     */
    public static List<Segment> splitPairs(String text) {
        List<Segment> out = new ArrayList<>();
        if (text == null || text.isEmpty()) {
            return out;
        }
        for (String raw : text.split("&", -1)) {
            if (raw.isEmpty()) {
                continue;
            }
            int eq = raw.indexOf('=');
            if (eq < 0) {
                out.add(new Segment(raw, "", raw));
            } else {
                out.add(new Segment(raw.substring(0, eq), raw.substring(eq + 1), raw));
            }
        }
        return out;
    }

    public static String joinPairs(List<Segment> segments) {
        StringBuilder sb = new StringBuilder();
        for (Segment segment : segments) {
            if (sb.length() > 0) {
                sb.append('&');
            }
            sb.append(segment.raw());
        }
        return sb.toString();
    }

    /**
     * Heuristic used only when a request has no Content-Type header at all.
     */
    public static boolean looksUrlEncoded(String body) {
        return body != null && !body.isEmpty() && LOOKS_URL_ENCODED.matcher(body).matches();
    }

    /**
     * Extracts the boundary parameter from a {@code multipart/form-data} Content-Type value.
     */
    public static String multipartBoundary(String contentType) {
        if (contentType == null) {
            return null;
        }
        int separator = contentType.indexOf(';');
        if (separator < 0 || !"multipart/form-data".equalsIgnoreCase(contentType.substring(0, separator).trim())) {
            return null;
        }
        String boundary = parameter(contentType, "boundary");
        return boundary == null || boundary.isBlank() || boundary.contains("\r") || boundary.contains("\n")
                ? null : boundary;
    }

    /**
     * Parses a {@code multipart/form-data} body. Returns {@code null} unless the body is a
     * well-formed sequence of parts terminated by the closing boundary.
     */
    public static Multipart parseMultipart(String body, String boundary) {
        if (body == null || boundary == null || boundary.isEmpty()) {
            return null;
        }
        final String delimiter = "--" + boundary;
        final int n = body.length();

        List<Segment> parts = new ArrayList<>();
        String preamble = "";
        String lineEnding = null;
        int contentStart = -1; // start of the part currently being read, or -1 before the first delimiter
        int from = 0;

        while (true) {
            int at = body.indexOf(delimiter, from);
            if (at < 0) {
                return null; // ran out of input before the closing boundary
            }
            from = at + delimiter.length();
            if (at != 0 && body.charAt(at - 1) != '\n') {
                continue; // boundary text inside a line is not a delimiter
            }
            int after = at + delimiter.length();
            boolean closing = body.startsWith("--", after);
            int lineBreakAt = skipBlanks(body, closing ? after + 2 : after, n);
            String thisLineEnding = null;
            if (!closing || lineBreakAt != n) {
                if (body.startsWith("\r\n", lineBreakAt)) {
                    thisLineEnding = "\r\n";
                } else if (lineBreakAt < n && body.charAt(lineBreakAt) == '\n') {
                    thisLineEnding = "\n";
                } else {
                    continue; // e.g. a longer boundary that merely starts with ours
                }
            }

            if (contentStart < 0) {
                preamble = body.substring(0, at);
            } else {
                int contentEnd = at;
                if (contentEnd - 2 >= contentStart && body.startsWith("\r\n", contentEnd - 2)) {
                    contentEnd -= 2;
                } else if (contentEnd - 1 >= contentStart && body.charAt(contentEnd - 1) == '\n') {
                    contentEnd -= 1;
                }
                parts.add(toPartSegment(body.substring(Math.min(contentStart, contentEnd), contentEnd)));
            }

            if (closing) {
                return new Multipart(boundary, lineEnding == null ? "\r\n" : lineEnding,
                        List.copyOf(parts), preamble, body.substring(at));
            }
            if (lineEnding == null) {
                lineEnding = thisLineEnding;
            }
            contentStart = lineBreakAt + thisLineEnding.length();
            from = contentStart;
        }
    }

    private static int skipBlanks(String s, int idx, int limit) {
        while (idx < limit && (s.charAt(idx) == ' ' || s.charAt(idx) == '\t')) {
            idx++;
        }
        return idx;
    }

    private static Segment toPartSegment(String rawPart) {
        int headerEnd = rawPart.indexOf("\r\n\r\n");
        int separatorLength = 4;
        int bareLf = rawPart.indexOf("\n\n");
        if (headerEnd < 0 || (bareLf >= 0 && bareLf < headerEnd)) {
            headerEnd = bareLf;
            separatorLength = 2;
        }
        String headers = headerEnd < 0 ? rawPart : rawPart.substring(0, headerEnd);
        String content = headerEnd < 0 ? "" : rawPart.substring(headerEnd + separatorLength);

        String name = null;
        String filename = null;
        for (String line : headers.split("\r?\n")) {
            if (line.regionMatches(true, 0, "content-disposition:", 0, "content-disposition:".length())) {
                name = parameter(line, "name");
                filename = parameter(line, "filename");
                break;
            }
        }
        String value = filename != null
                ? "[file \"" + filename + "\", " + content.length() + " bytes]"
                : content;
        return new Segment(name == null || name.isEmpty() ? "(unnamed part)" : name, value, rawPart);
    }

    /** Reads whole parameters, ignoring semicolons and parameter-like text inside quoted values. */
    private static String parameter(String header, String wanted) {
        int pos = header.indexOf(';');
        int n = header.length();
        while (pos >= 0 && pos < n) {
            int start = ++pos;
            while (pos < n && header.charAt(pos) != '=' && header.charAt(pos) != ';') {
                pos++;
            }
            if (pos == n || header.charAt(pos) == ';') {
                continue;
            }
            boolean match = wanted.equalsIgnoreCase(header.substring(start, pos).trim());
            pos = skipBlanks(header, pos + 1, n);
            if (pos < n && header.charAt(pos) == '"') {
                StringBuilder value = new StringBuilder();
                for (pos++; pos < n && header.charAt(pos) != '"'; pos++) {
                    if (header.charAt(pos) == '\\' && pos + 1 < n) {
                        pos++;
                    }
                    value.append(header.charAt(pos));
                }
                if (pos == n) {
                    return null; // unterminated quoted value
                }
                pos = skipBlanks(header, pos + 1, n);
                if (pos < n && header.charAt(pos) != ';') {
                    return null;
                }
                if (match) {
                    return value.toString();
                }
            } else {
                int end = header.indexOf(';', pos);
                if (match) {
                    return header.substring(pos, end < 0 ? n : end).trim();
                }
                pos = end;
            }
        }
        return null;
    }
}
