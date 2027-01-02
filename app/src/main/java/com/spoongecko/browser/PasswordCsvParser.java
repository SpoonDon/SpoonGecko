package com.spoongecko.browser;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Universal RFC 4180 password CSV/TSV parser supporting exports from Firefox, Chrome/Edge/Brave/
 * Opera/Vivaldi, Safari/iCloud, Bitwarden, 1Password, LastPass, Dashlane, KeePass/KeePassXC,
 * Proton Pass, NordPass, RoboForm, Enpass, Keeper, and generic spreadsheet exports.
 *
 * Also exposes {@link RawTable} and {@link #parseWithMapping} so unrecognized custom CSV headers
 * can be mapped interactively by the user.
 */
final class PasswordCsvParser {

    static final int MAX_FILE_BYTES = 10 * 1024 * 1024; // 10 MB
    static final int MAX_ROWS = 10_000;
    static final int MAX_CELL_CHARS = 100_000;

    enum ParseStatus {
        OK,
        NEEDS_MAPPING,
        EMPTY_OR_INVALID
    }

    static final class ParsedEntry {
        final String origin;
        final String formActionOrigin;
        final String httpRealm;
        final String username;
        final char[] password;

        ParsedEntry(String origin, String formActionOrigin, String httpRealm,
                    String username, char[] password) {
            this.origin = origin;
            this.formActionOrigin = formActionOrigin == null ? "" : formActionOrigin;
            this.httpRealm = httpRealm == null ? "" : httpRealm;
            this.username = username == null ? "" : username;
            this.password = password;
        }

        void wipe() {
            PasswordVaultCrypto.wipe(password);
        }
    }

    static final class RawTable {
        final char delimiter;
        final List<List<String>> rows;

        RawTable(char delimiter, List<List<String>> rows) {
            this.delimiter = delimiter;
            this.rows = rows;
        }

        int maxColumns() {
            int max = 0;
            final int limit = Math.min(rows.size(), 10);
            for (int i = 0; i < limit; i++) {
                max = Math.max(max, rows.get(i).size());
            }
            return max;
        }

        List<String> headerRow() {
            return rows.isEmpty() ? new ArrayList<>() : rows.get(0);
        }

        void wipe() {
            for (List<String> r : rows) {
                r.clear();
            }
            rows.clear();
        }
    }

    static final class ParseResult {
        final ParseStatus status;
        final String detectedFormat;
        final char delimiter;
        final List<ParsedEntry> entries;
        final int skippedNonLogin;
        final int skippedInvalid;
        final RawTable rawTable; // retained only when status == NEEDS_MAPPING

        private ParseResult(ParseStatus status, String detectedFormat, char delimiter,
                            List<ParsedEntry> entries, int skippedNonLogin,
                            int skippedInvalid, RawTable rawTable) {
            this.status = status;
            this.detectedFormat = detectedFormat;
            this.delimiter = delimiter;
            this.entries = entries;
            this.skippedNonLogin = skippedNonLogin;
            this.skippedInvalid = skippedInvalid;
            this.rawTable = rawTable;
        }

        static ParseResult ok(String format, char delimiter, List<ParsedEntry> entries,
                              int skippedNonLogin, int skippedInvalid) {
            return new ParseResult(ParseStatus.OK, format, delimiter,
                    entries, skippedNonLogin, skippedInvalid, null);
        }

        static ParseResult needsMapping(RawTable table) {
            return new ParseResult(ParseStatus.NEEDS_MAPPING, "Custom CSV",
                    table.delimiter, new ArrayList<>(), 0, 0, table);
        }

        static ParseResult invalid() {
            return new ParseResult(ParseStatus.EMPTY_OR_INVALID, "", ',',
                    new ArrayList<>(), 0, 0, null);
        }

        void wipe() {
            for (ParsedEntry e : entries) {
                if (e != null) e.wipe();
            }
            entries.clear();
            if (rawTable != null) rawTable.wipe();
        }
    }

    private static final String[] URL_ALIASES = {
            "url", "loginuri", "uri", "website", "websiteurl", "webaddress",
            "site", "siteurl", "loginurl", "host", "hostname", "domain",
            "origin", "matchurl", "address", "server", "link", "weblink"
    };

    private static final String[] FORM_ACTION_ALIASES = {
            "formactionorigin", "formaction", "actionurl"
    };

    private static final String[] USERNAME_ALIASES = {
            "username", "loginusername", "login", "user", "userid", "uname",
            "account", "accountname", "loginname", "userlogin", "username1",
            "email", "emailaddress", "mail", "handle", "member", "id"
    };

    private static final String[] USERNAME_FALLBACK_ALIASES = {
            "username2", "username3", "email", "emailaddress", "secondaryusername",
            "altusername", "phone"
    };

    private static final String[] PASSWORD_ALIASES = {
            "password", "loginpassword", "pwd", "pass", "passwd", "passphrase",
            "secret", "pw", "loginpwd", "userpassword", "pin"
    };

    private static final String[] REALM_ALIASES = {
            "httprealm", "realm", "authrealm"
    };

    private static final String[] TYPE_ALIASES = {
            "type", "itemtype", "entrytype", "recordtype"
    };

    private static final Set<String> ALLOWED_LOGIN_TYPES = new HashSet<>(Arrays.asList(
            "login", "logins", "password", "passwords", "web", "website",
            "webform", "account", "1"
    ));

    private static final Set<String> NON_LOGIN_TYPES = new HashSet<>(Arrays.asList(
            "note", "notes", "securenote", "card", "creditcard", "paymentcard",
            "identity", "ssh", "sshkey", "bank", "bankaccount", "wifi", "wireless",
            "license", "softwarelicense", "passport", "driverlicense", "driverslicense",
            "ssn", "socialsecurity", "document", "membership", "reward",
            "personalinfo", "personalinformation", "address", "contact", "2", "3", "4"
    ));

    private PasswordCsvParser() {}

    static ParseResult parseBytes(byte[] rawBytes) {
        if (rawBytes == null || rawBytes.length == 0 || rawBytes.length > MAX_FILE_BYTES) {
            return ParseResult.invalid();
        }
        final String text = decodeText(rawBytes);
        return parseText(text);
    }

    static ParseResult parseText(String text) {
        if (text == null) return ParseResult.invalid();
        final String cleaned = stripBom(text);
        if (cleaned.trim().isEmpty()) return ParseResult.invalid();

        final char delimiter = detectDelimiter(cleaned);
        final List<List<String>> rows = tokenize(cleaned, delimiter);
        if (rows.isEmpty()) return ParseResult.invalid();

        final RawTable table = new RawTable(delimiter, rows);
        final List<String> header = rows.get(0);
        final Map<String, Integer> headerMap = buildHeaderMap(header);

        final int urlCol = findFirstColumn(headerMap, URL_ALIASES);
        final int passCol = findFirstColumn(headerMap, PASSWORD_ALIASES);
        if (urlCol < 0 || passCol < 0) {
            if (table.maxColumns() >= 2) {
                return ParseResult.needsMapping(table);
            }
            table.wipe();
            return ParseResult.invalid();
        }

        final int userCol = findFirstColumn(headerMap, USERNAME_ALIASES);
        final List<Integer> userFallbackCols = findAllColumns(headerMap, USERNAME_FALLBACK_ALIASES, userCol);
        final int formActionCol = findFirstColumn(headerMap, FORM_ACTION_ALIASES);
        final int realmCol = findFirstColumn(headerMap, REALM_ALIASES);
        final int typeCol = findFirstColumn(headerMap, TYPE_ALIASES);
        final String format = detectFormatName(headerMap);

        return extractEntries(
                table, format, 1, urlCol, userCol, userFallbackCols,
                passCol, formActionCol, realmCol, typeCol);
    }

    /** Parses an already-tokenized table using user-chosen column indexes. */
    static ParseResult parseWithMapping(
            RawTable table,
            int urlCol,
            int userCol,
            int passCol,
            int realmCol,
            boolean firstRowIsHeader) {
        if (table == null || table.rows.isEmpty() || urlCol < 0 || passCol < 0) {
            return ParseResult.invalid();
        }
        final int startRow = firstRowIsHeader ? 1 : 0;
        return extractEntries(
                table, "Custom CSV", startRow, urlCol, userCol,
                new ArrayList<>(), passCol, -1, realmCol, -1);
    }

    private static ParseResult extractEntries(
            RawTable table,
            String format,
            int startRow,
            int urlCol,
            int userCol,
            List<Integer> userFallbackCols,
            int passCol,
            int formActionCol,
            int realmCol,
            int typeCol) {
        final List<ParsedEntry> entries = new ArrayList<>();
        int skippedNonLogin = 0;
        int skippedInvalid = 0;

        for (int r = startRow; r < table.rows.size(); r++) {
            final List<String> row = table.rows.get(r);
            if (isBlankRow(row)) continue;

            if (typeCol >= 0) {
                final String rawType = normalizeHeaderKey(cell(row, typeCol));
                if (!rawType.isEmpty() && !ALLOWED_LOGIN_TYPES.contains(rawType)) {
                    if (NON_LOGIN_TYPES.contains(rawType)) {
                        skippedNonLogin++;
                        continue;
                    }
                    // For unknown numeric/vendor types, skip only if no valid URL or password.
                }
            }

            final String rawUrl = cell(row, urlCol);
            if (isLastPassSecureNote(rawUrl)) {
                skippedNonLogin++;
                continue;
            }
            final String origin = normalizeImportedOrigin(rawUrl);
            final String rawPassword = cell(row, passCol);
            if (origin.isEmpty() || rawPassword.isEmpty()) {
                skippedInvalid++;
                continue;
            }

            String username = userCol >= 0 ? cell(row, userCol).trim() : "";
            if (username.isEmpty() && userFallbackCols != null) {
                for (int fc : userFallbackCols) {
                    final String candidate = cell(row, fc).trim();
                    if (!candidate.isEmpty()) {
                        username = candidate;
                        break;
                    }
                }
            }

            final String formAction = formActionCol >= 0
                    ? normalizeImportedOrigin(cell(row, formActionCol)) : "";
            final String realm = realmCol >= 0
                    ? LoginOrigin.normalizeRealm(cell(row, realmCol)) : "";

            entries.add(new ParsedEntry(origin, formAction, realm, username,
                    rawPassword.toCharArray()));
        }

        return ParseResult.ok(format, table.delimiter, entries, skippedNonLogin, skippedInvalid);
    }

    /**
     * Normalizes URLs exported by browsers and password managers:
     * - Picks the first valid http(s) entry when a cell holds multiple separated URIs.
     * - Adds https:// when an export stores a bare hostname/path like "github.com".
     * - Rejects non-http(s) schemes (android://, javascript:, file:, etc.).
     */
    static String normalizeImportedOrigin(String rawCell) {
        if (rawCell == null) return "";
        final String trimmed = rawCell.trim();
        if (trimmed.isEmpty()) return "";

        final String direct = tryNormalizeSingleUrl(trimmed);
        if (!direct.isEmpty()) return direct;

        // Multi-URI cell (e.g., separated by newline, semicolon, comma, or whitespace)
        final String[] parts = trimmed.split("[\\r\\n;,\\s]+");
        for (String part : parts) {
            final String candidate = tryNormalizeSingleUrl(part.trim());
            if (!candidate.isEmpty()) return candidate;
        }
        return "";
    }

    private static String tryNormalizeSingleUrl(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        if (raw.contains("://")) {
            return LoginOrigin.normalizeOrigin(raw);
        }
        if (raw.startsWith("[")) {
            final int close = raw.indexOf(']');
            if (close > 1) {
                return LoginOrigin.normalizeOrigin("https://" + raw);
            }
            return "";
        }
        // Reject explicit non-http schemes like "mailto:", "javascript:", "data:"
        final int colon = raw.indexOf(':');
        final int slash = raw.indexOf('/');
        if (colon > 0 && (slash < 0 || colon < slash)) {
            final String beforeColon = raw.substring(0, colon);
            // Allow host:port (digits after colon)
            final String afterColon = raw.substring(colon + 1);
            final int portEnd = slash >= 0 ? afterColon.indexOf('/') : afterColon.length();
            final String portPart = portEnd >= 0 ? afterColon.substring(0, portEnd) : afterColon;
            if (!isDigitsOnly(portPart) || beforeColon.isEmpty()) {
                return "";
            }
        }
        if (raw.contains(".") || raw.startsWith("localhost")) {
            return LoginOrigin.normalizeOrigin("https://" + raw);
        }
        return "";
    }

    private static boolean isDigitsOnly(String s) {
        if (s == null || s.isEmpty()) return false;
        for (int i = 0; i < s.length(); i++) {
            final char c = s.charAt(i);
            if (c < '0' || c > '9') return false;
        }
        return true;
    }

    private static boolean isLastPassSecureNote(String rawUrl) {
        if (rawUrl == null) return false;
        final String low = rawUrl.trim().toLowerCase(Locale.ROOT);
        return "http://sn".equals(low) || "https://sn".equals(low) || "sn".equals(low);
    }

    private static String decodeText(byte[] bytes) {
        if (bytes.length >= 3
                && (bytes[0] & 0xFF) == 0xEF
                && (bytes[1] & 0xFF) == 0xBB
                && (bytes[2] & 0xFF) == 0xBF) {
            return new String(bytes, 3, bytes.length - 3, StandardCharsets.UTF_8);
        }
        if (bytes.length >= 2 && (bytes[0] & 0xFF) == 0xFF && (bytes[1] & 0xFF) == 0xFE) {
            return new String(bytes, 2, bytes.length - 2, StandardCharsets.UTF_16LE);
        }
        if (bytes.length >= 2 && (bytes[0] & 0xFF) == 0xFE && (bytes[1] & 0xFF) == 0xFF) {
            return new String(bytes, 2, bytes.length - 2, StandardCharsets.UTF_16BE);
        }
        // Heuristic for BOM-less UTF-16LE/BE files
        final int sample = Math.min(bytes.length, 64);
        int oddNulls = 0;
        int evenNulls = 0;
        for (int i = 0; i < sample; i++) {
            if (bytes[i] == 0) {
                if ((i & 1) == 0) evenNulls++; else oddNulls++;
            }
        }
        if (oddNulls > sample / 4 && evenNulls == 0) {
            return new String(bytes, Charset.forName("UTF-16LE"));
        }
        if (evenNulls > sample / 4 && oddNulls == 0) {
            return new String(bytes, Charset.forName("UTF-16BE"));
        }
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private static String stripBom(String text) {
        if (text != null && !text.isEmpty() && text.charAt(0) == '\uFEFF') {
            return text.substring(1);
        }
        return text;
    }

    static char detectDelimiter(String text) {
        final String firstLine = firstDataLine(text);
        if (firstLine.isEmpty()) return ',';
        final char[] candidates = {',', ';', '\t', '|'};
        char best = ',';
        int bestCount = 0;
        for (char delim : candidates) {
            final int count = countUnquotedDelimiters(firstLine, delim);
            if (count > bestCount) {
                bestCount = count;
                best = delim;
            }
        }
        return best;
    }

    private static String firstDataLine(String text) {
        final int len = text.length();
        int i = 0;
        while (i < len) {
            int end = i;
            while (end < len && text.charAt(end) != '\n' && text.charAt(end) != '\r') {
                end++;
            }
            final String line = text.substring(i, end).trim();
            if (!line.isEmpty() && !line.startsWith("#")) {
                return line;
            }
            i = end + 1;
            if (end < len && text.charAt(end) == '\r' && i < len && text.charAt(i) == '\n') {
                i++;
            }
        }
        return "";
    }

    private static int countUnquotedDelimiters(String line, char delim) {
        boolean inQuotes = false;
        int count = 0;
        for (int i = 0; i < line.length(); i++) {
            final char c = line.charAt(i);
            if (c == '"') {
                if (inQuotes && i + 1 < line.length() && line.charAt(i + 1) == '"') {
                    i++;
                } else {
                    inQuotes = !inQuotes;
                }
            } else if (c == delim && !inQuotes) {
                count++;
            }
        }
        return count;
    }

    /** RFC 4180 tokenizer handling quotes, escaped quotes, embedded newlines, and leading comments. */
    static List<List<String>> tokenize(String text, char delimiter) {
        final List<List<String>> rows = new ArrayList<>();
        final int len = text.length();
        int i = 0;
        boolean seenHeader = false;

        while (i < len && rows.size() < MAX_ROWS) {
            // Skip leading comment/blank lines before header
            if (!seenHeader) {
                int lineStart = i;
                while (lineStart < len && (text.charAt(lineStart) == ' ' || text.charAt(lineStart) == '\t')) {
                    lineStart++;
                }
                if (lineStart < len && (text.charAt(lineStart) == '#'
                        || text.charAt(lineStart) == '\n' || text.charAt(lineStart) == '\r')) {
                    while (i < len && text.charAt(i) != '\n' && text.charAt(i) != '\r') i++;
                    if (i < len && text.charAt(i) == '\r') i++;
                    if (i < len && text.charAt(i) == '\n') i++;
                    continue;
                }
            }

            final List<String> row = new ArrayList<>();
            final StringBuilder cell = new StringBuilder();
            boolean inQuotes = false;
            boolean fieldStarted = false;

            while (i < len) {
                final char c = text.charAt(i);
                if (inQuotes) {
                    if (c == '"') {
                        if (i + 1 < len && text.charAt(i + 1) == '"') {
                            if (cell.length() < MAX_CELL_CHARS) cell.append('"');
                            i += 2;
                        } else {
                            inQuotes = false;
                            i++;
                        }
                    } else {
                        if (cell.length() < MAX_CELL_CHARS) cell.append(c);
                        i++;
                    }
                } else {
                    if (c == '"' && !fieldStarted) {
                        inQuotes = true;
                        fieldStarted = true;
                        i++;
                    } else if (c == delimiter) {
                        row.add(cell.toString());
                        cell.setLength(0);
                        fieldStarted = false;
                        i++;
                    } else if (c == '\r' || c == '\n') {
                        if (c == '\r' && i + 1 < len && text.charAt(i + 1) == '\n') {
                            i += 2;
                        } else {
                            i++;
                        }
                        break;
                    } else {
                        if (cell.length() < MAX_CELL_CHARS) cell.append(c);
                        fieldStarted = true;
                        i++;
                    }
                }
            }
            row.add(cell.toString());
            if (!isBlankRow(row)) {
                rows.add(row);
                seenHeader = true;
            }
        }
        return rows;
    }

    private static Map<String, Integer> buildHeaderMap(List<String> header) {
        final Map<String, Integer> map = new HashMap<>();
        for (int i = 0; i < header.size(); i++) {
            final String key = normalizeHeaderKey(header.get(i));
            if (!key.isEmpty() && !map.containsKey(key)) {
                map.put(key, i);
            }
        }
        return map;
    }

    static String normalizeHeaderKey(String raw) {
        if (raw == null) return "";
        final String stripped = stripBom(raw).trim().toLowerCase(Locale.ROOT);
        final StringBuilder sb = new StringBuilder(stripped.length());
        for (int i = 0; i < stripped.length(); i++) {
            final char c = stripped.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')) {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static int findFirstColumn(Map<String, Integer> map, String[] aliases) {
        for (String alias : aliases) {
            final Integer idx = map.get(alias);
            if (idx != null) return idx;
        }
        return -1;
    }

    private static List<Integer> findAllColumns(
            Map<String, Integer> map, String[] aliases, int excludeIdx) {
        final List<Integer> cols = new ArrayList<>();
        for (String alias : aliases) {
            final Integer idx = map.get(alias);
            if (idx != null && idx != excludeIdx && !cols.contains(idx)) {
                cols.add(idx);
            }
        }
        return cols;
    }

    private static String detectFormatName(Map<String, Integer> map) {
        if (map.containsKey("loginuri") || map.containsKey("loginusername")
                || map.containsKey("loginpassword")) {
            return "Bitwarden CSV";
        }
        if (map.containsKey("httprealm") || map.containsKey("formactionorigin")
                || map.containsKey("timepasswordchanged")) {
            return "Firefox CSV";
        }
        if (map.containsKey("otpauth")) {
            return "Safari / iCloud CSV";
        }
        if (map.containsKey("grouping") && map.containsKey("extra")) {
            return "LastPass CSV";
        }
        if (map.containsKey("username2") || map.containsKey("username3")) {
            return "Dashlane CSV";
        }
        if (map.containsKey("group") && map.containsKey("totp")) {
            return "KeePass CSV";
        }
        if (map.containsKey("vault") && map.containsKey("email")) {
            return "Proton Pass CSV";
        }
        if (map.containsKey("cardholdername")) {
            return "NordPass CSV";
        }
        if (map.containsKey("matchurl") && map.containsKey("pwd")) {
            return "RoboForm CSV";
        }
        if (map.containsKey("name") && map.containsKey("url")
                && map.containsKey("username") && map.containsKey("password")) {
            return "Chrome / Chromium CSV";
        }
        if (map.containsKey("title") && map.containsKey("url") && map.containsKey("password")) {
            return "1Password / KeePass CSV";
        }
        return "Password CSV";
    }

    /**
     * Serializes vault logins to RFC 4180 UTF-8 CSV compatible with both Firefox and Chrome
     * (and other standard importers). Preserves exact password characters without altering
     * prefixes so passwords starting with '=', '+', '-', or '@' remain valid on re-import.
     */
    static byte[] exportToCsvBytes(PasswordBackupCrypto.BackupPayload payload) {
        final StringBuilder sb = new StringBuilder();
        sb.append("name,url,username,password,httpRealm,formActionOrigin,timeCreated,timeLastUsed,timePasswordChanged\n");
        if (payload != null && payload.logins != null) {
            for (PasswordBackupCrypto.BackupEntry e : payload.logins) {
                if (e == null || e.password == null || e.password.length == 0) continue;
                final String origin = LoginOrigin.normalizeOrigin(e.origin);
                if (origin.isEmpty()) continue;
                final String name = LoginOrigin.extractHost(origin);
                appendCsvCell(sb, name);
                sb.append(',');
                appendCsvCell(sb, origin);
                sb.append(',');
                appendCsvCell(sb, e.username);
                sb.append(',');
                appendCsvChars(sb, e.password);
                sb.append(',');
                appendCsvCell(sb, e.httpRealm);
                sb.append(',');
                appendCsvCell(sb, e.formActionOrigin);
                sb.append(',');
                sb.append(Math.max(0L, e.createdAt));
                sb.append(',');
                sb.append(Math.max(0L, e.lastUsedAt));
                sb.append(',');
                sb.append(Math.max(0L, e.updatedAt));
                sb.append('\n');
            }
        }
        final java.nio.ByteBuffer bb = java.nio.charset.StandardCharsets.UTF_8.encode(
                java.nio.CharBuffer.wrap(sb));
        final byte[] out = new byte[bb.remaining()];
        bb.get(out);
        if (bb.hasArray()) Arrays.fill(bb.array(), (byte) 0);
        // Zero StringBuilder contents so passwords are not left behind in its internal buffer.
        for (int i = 0; i < sb.length(); i++) {
            sb.setCharAt(i, '\0');
        }
        return out;
    }

    private static void appendCsvCell(StringBuilder sb, String value) {
        final String safe = value == null ? "" : value;
        boolean needsQuote = false;
        for (int i = 0; i < safe.length(); i++) {
            final char c = safe.charAt(i);
            if (c == ',' || c == '"' || c == '\n' || c == '\r') {
                needsQuote = true;
                break;
            }
        }
        if (!needsQuote && !safe.isEmpty()
                && (Character.isWhitespace(safe.charAt(0))
                || Character.isWhitespace(safe.charAt(safe.length() - 1)))) {
            needsQuote = true;
        }
        if (!needsQuote) {
            sb.append(safe);
            return;
        }
        sb.append('"');
        for (int i = 0; i < safe.length(); i++) {
            final char c = safe.charAt(i);
            if (c == '"') sb.append("\"\"");
            else sb.append(c);
        }
        sb.append('"');
    }

    private static void appendCsvChars(StringBuilder sb, char[] chars) {
        boolean needsQuote = false;
        for (char c : chars) {
            if (c == ',' || c == '"' || c == '\n' || c == '\r') {
                needsQuote = true;
                break;
            }
        }
        if (!needsQuote && chars.length > 0
                && (Character.isWhitespace(chars[0])
                || Character.isWhitespace(chars[chars.length - 1]))) {
            needsQuote = true;
        }
        if (!needsQuote) {
            sb.append(chars);
            return;
        }
        sb.append('"');
        for (char c : chars) {
            if (c == '"') sb.append("\"\"");
            else sb.append(c);
        }
        sb.append('"');
    }

    private static String cell(List<String> row, int col) {
        if (row == null || col < 0 || col >= row.size()) return "";
        final String v = row.get(col);
        return v == null ? "" : v;
    }

    private static boolean isBlankRow(List<String> row) {
        if (row == null || row.isEmpty()) return true;
        for (String c : row) {
            if (c != null && !c.trim().isEmpty()) return false;
        }
        return true;
    }
}
