package com.patientcard.patient_card_backend.handover;

import java.net.InetAddress;
import java.net.URI;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Safety guard for anything sent to, or shown from, the hospital AI gateway.
 * Scrubbing is best-effort de-identification of known identifiers plus
 * ID-card / phone patterns; it is not a guarantee that free text contains
 * no other identifying detail, so the gateway must still be hospital-approved.
 */
final class HandoverGuard {
    private HandoverGuard() {}

    // ---------- scrubbing ----------

    private static final Pattern ID_CARD_18 = Pattern.compile("(?<![0-9A-Za-z])\\d{17}[0-9Xx](?![0-9A-Za-z])");
    private static final Pattern ID_CARD_15 = Pattern.compile("(?<![0-9A-Za-z])\\d{15}(?![0-9A-Za-z])");
    private static final Pattern MOBILE = Pattern.compile("(?<!\\d)(?:\\+?86[- ]?)?1[3-9]\\d(?:[- ]?\\d{4}){2}(?!\\d)");
    private static final Pattern LANDLINE = Pattern.compile("(?<!\\d)0\\d{2,3}[- ]\\d{7,8}(?:[-转]\\d{1,6})?(?!\\d)");
    private static final Pattern SERVICE_NUMBER = Pattern.compile("(?<!\\d)[48]00[- ]?\\d{3}[- ]?\\d{4}(?!\\d)");

    /** Exact identifiers to remove, longest first so a name inside an id cannot survive. */
    static List<String[]> identifiers(String name, String mrn, String hisPid, String patientId) {
        Map<String, String> map = new LinkedHashMap<>();
        if (name != null && name.trim().length() >= 2 && !"未提供".equals(name.trim())) map.put(name.trim(), "〔患者〕");
        for (String id : new String[]{mrn, hisPid, patientId}) {
            if (id != null && id.trim().length() >= 3) map.put(id.trim(), "〔住院标识已隐藏〕");
        }
        List<String[]> out = new ArrayList<>();
        map.entrySet().stream()
                .sorted(Comparator.comparingInt((Map.Entry<String, String> e) -> e.getKey().length()).reversed())
                .forEach(e -> out.add(new String[]{e.getKey(), e.getValue()}));
        return out;
    }

    static List<String[]> identifiers(HandoverData.Snapshot snapshot) {
        String name = snapshot == null || snapshot.identity == null ? null : snapshot.identity.get("姓名");
        return identifiers(name,
                snapshot == null ? null : snapshot.mrn,
                snapshot == null ? null : snapshot.hisPid,
                snapshot == null ? null : snapshot.patientId);
    }

    static String scrub(String text, List<String[]> identifiers) {
        if (text == null) return null;
        String out = text;
        if (identifiers != null) {
            for (String[] pair : identifiers) out = out.replace(pair[0], pair[1]);
        }
        out = ID_CARD_18.matcher(out).replaceAll("〔证件号码已隐藏〕");
        out = MOBILE.matcher(out).replaceAll("〔联系电话已隐藏〕");
        out = LANDLINE.matcher(out).replaceAll("〔联系电话已隐藏〕");
        out = SERVICE_NUMBER.matcher(out).replaceAll("〔联系电话已隐藏〕");
        out = ID_CARD_15.matcher(out).replaceAll("〔证件号码已隐藏〕");
        return out;
    }

    // ---------- endpoint policy ----------

    /**
     * Default: private / loopback hosts only. A public host needs the explicit
     * allow-public switch; plain http needs the explicit allow-http-private
     * switch and is then still restricted to private / loopback hosts.
     */
    static void checkEndpoint(URI uri, boolean allowPublic, boolean allowHttpPrivate) {
        if (uri == null || uri.getHost() == null || uri.getUserInfo() != null
                || !Set.of("http", "https").contains(String.valueOf(uri.getScheme()).toLowerCase(Locale.ROOT))) {
            throw new IllegalArgumentException("endpoint");
        }
        boolean priv = isPrivateHost(uri.getHost());
        if (!priv && !allowPublic) throw new IllegalArgumentException("public endpoint not allowed");
        if ("http".equalsIgnoreCase(uri.getScheme()) && !(priv && allowHttpPrivate)) {
            throw new IllegalArgumentException("http endpoint not allowed");
        }
    }

    static boolean isPrivateHost(String host) {
        if (host == null || host.isBlank()) return false;
        String h = host.trim().toLowerCase(Locale.ROOT);
        if (h.startsWith("[") && h.endsWith("]")) h = h.substring(1, h.length() - 1);
        if (h.equals("localhost") || h.endsWith(".localhost")) return true;
        if (!h.contains(".") && !h.contains(":")) return true; // single-label intranet name
        for (String suffix : new String[]{".local", ".lan", ".internal", ".intranet", ".home", ".corp"}) {
            if (h.endsWith(suffix)) return true;
        }
        byte[] ip = parseIp(h);
        if (ip != null) return isPrivateAddress(ip);
        // FQDN: private only if every resolved address is private. Resolution
        // failure is treated as public (fail closed unless explicitly allowed).
        try {
            InetAddress[] all = InetAddress.getAllByName(h);
            if (all.length == 0) return false;
            for (InetAddress a : all) if (!isPrivateAddress(a.getAddress())) return false;
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private static byte[] parseIp(String h) {
        if (h.contains(":")) {
            try { return InetAddress.getByName(h).getAddress(); } catch (Exception e) { return null; }
        }
        String[] parts = h.split("\\.", -1);
        if (parts.length != 4) return null;
        byte[] out = new byte[4];
        for (int i = 0; i < 4; i++) {
            if (!parts[i].matches("\\d{1,3}")) return null;
            int v = Integer.parseInt(parts[i]);
            if (v > 255) return null;
            out[i] = (byte) v;
        }
        return out;
    }

    private static boolean isPrivateAddress(byte[] a) {
        if (a.length == 4) {
            int b0 = a[0] & 0xff, b1 = a[1] & 0xff;
            return b0 == 10 || b0 == 127 || (b0 == 172 && b1 >= 16 && b1 <= 31)
                    || (b0 == 192 && b1 == 168) || (b0 == 169 && b1 == 254)
                    || (b0 == 100 && b1 >= 64 && b1 <= 127) || b0 == 0;
        }
        if (a.length == 16) {
            boolean loopback = true;
            for (int i = 0; i < 15; i++) if (a[i] != 0) loopback = false;
            if (loopback && a[15] == 1) return true;
            int b0 = a[0] & 0xff, b1 = a[1] & 0xff;
            if ((b0 & 0xfe) == 0xfc) return true;              // fc00::/7 unique local
            if (b0 == 0xfe && (b1 & 0xc0) == 0x80) return true; // fe80::/10 link local
            // IPv4-mapped ::ffff:a.b.c.d
            boolean mapped = a[10] == (byte) 0xff && a[11] == (byte) 0xff;
            for (int i = 0; i < 10 && mapped; i++) if (a[i] != 0) mapped = false;
            if (mapped) return isPrivateAddress(new byte[]{a[12], a[13], a[14], a[15]});
        }
        return false;
    }

    // ---------- output validation ----------

    static final class Invalid extends IllegalStateException {
        Invalid(String category) { super(category); }
    }

    private static final Set<String> ENGLISH_WHITELIST = Set.of(
            "sofa", "braden", "spo2", "apache", "gcs", "rass", "vte", "crrt", "ecmo", "iabp",
            "mri", "ct", "icu", "isbar", "mrsa", "crab", "crkp", "pao2", "paco2", "ph", "fio2",
            "peep", "map", "cvp", "wbc", "crp", "pct", "plt", "lac", "bmi", "dna", "hiv", "hbv",
            "hcv", "cam", "cpot", "bps", "nrs", "morse", "norton", "waterlow", "must",
            "mmhg", "mmol", "umol", "mg", "ml", "kg", "cm", "mm", "iu", "ug", "ng", "pg",
            "ii", "iii", "iv", "a", "b", "s", "r", "i", "ne", "oi", "pf", "hfnc", "niv", "cpap",
            "cvvh", "abg", "bnp", "probnp", "dvt", "pe", "vas", "nrs2002", "hb", "tbil", "cr",
            "bun", "na", "ca", "cl", "glu", "hco3", "be", "icp", "cpp", "evd", "picc", "cvc",
            "ecg", "eeg", "foley",
            "bipap", "ards", "copd", "dic", "aki", "mods", "sepsis", "shock", "sirs", "qsofa");
    private static final Pattern ENGLISH_TOKEN = Pattern.compile("[A-Za-z][A-Za-z0-9_]*");
    private static final Pattern FORBIDDEN = Pattern.compile(
            "(确诊为|明确诊断为|诊断明确为|可以确诊|已确诊"
                    + "|建议\\s*(立即\\s*)?(加用|停用|停药|换用|改用|给予|使用|开始|增加|减少|调整|静脉|口服|泵入|推注|滴注|插管|拔管|手术|透析|输血|抗感染|升压|镇静)"
                    + "|推荐\\s*(使用|给予|加用|换用|改用)"
                    + "|应\\s*(立即\\s*)?(给予|加用|停用|停药|换用|改用|开始|增加|减少|调整|插管|拔管|手术|透析|输血)"
                    + "|需要\\s*(立即\\s*)?(加用|停用|换用|插管|拔管|手术|透析|输血)"
                    + "|拟行|计划行|决定行)");
    private static final String UNIT =
            "(?:mmHg|mmol/L|μmol/L|umol/L|mg/dL|mg/L|g/L|g/dL|mL/h|ml/h|μg/kg/min|ug/kg/min|mg/kg|μg|ug|mg|g|kg|mL|ml|L|℃|°C|摄氏度|次/分|%|cm|mm|U/L|IU|U|小时|分钟|天|分|次)";
    private static final Pattern NUMBER_UNIT = Pattern.compile("(\\d+(?:\\.\\d+)?)\\s*(" + UNIT + ")(?![A-Za-z/])");
    private static final Pattern CITATION = Pattern.compile("\\[([A-Z]\\d+)\\]");

    /**
     * Validate a model draft against the sources it was given. Every factual
     * sentence in every present section must cite a source; every
     * number+unit must be findable in the sources cited by that section;
     * definitive-diagnosis / new-treatment phrasing and English field names
     * (outside a small clinical-abbreviation whitelist) are rejected.
     */
    static void validateDraft(String text, Map<String, HandoverData.Source> byId) {
        Map<String, String> sections = HandoverAi.sections(text);
        boolean anyContent = false;
        for (Map.Entry<String, String> e : sections.entrySet()) {
            String body = e.getValue() == null ? "" : e.getValue().trim();
            if (body.isEmpty() || body.equals("待核对") || body.equals("待人工确认")) continue;
            anyContent = true;
            Set<String> cited = citedIds(body);
            for (String id : cited) if (!byId.containsKey(id)) throw new Invalid("引用了不存在的来源");
            for (String sentence : body.split("[。；;\\n]+")) {
                String s = sentence.trim();
                if (s.length() <= 2 || s.equals("待核对") || s.equals("待人工确认")
                        || (s.length() <= 12 && (s.endsWith("：") || s.endsWith(":")))
                        || s.contains("无明确记录") && s.contains("待人工确认")
                        || s.contains("无明确记录") && s.contains("待核对")) continue;
                if (citedIds(s).isEmpty()) throw new Invalid("存在无来源引用的表述");
            }
            List<HandoverData.Source> citedSources = new ArrayList<>();
            for (String id : cited) citedSources.add(byId.get(id));
            checkNumbers(body, citedSources);
            checkForbiddenAndEnglish(body);
        }
        if (!anyContent) throw new Invalid("草稿无可用内容");
    }

    /** Trend reasons carry no citations; validate against the candidate corpus instead. */
    static void validateReason(String reason, Collection<String> corpus) {
        if (reason == null || reason.isBlank()) throw new Invalid("理由为空");
        List<HandoverData.Source> fake = new ArrayList<>();
        for (String c : corpus) {
            HandoverData.Source s = new HandoverData.Source();
            s.title = ""; s.text = c == null ? "" : c;
            fake.add(s);
        }
        checkNumbers(reason, fake);
        checkForbiddenAndEnglish(reason);
    }

    static Set<String> citedIds(String text) {
        Set<String> out = new LinkedHashSet<>();
        Matcher m = CITATION.matcher(text == null ? "" : text);
        while (m.find()) out.add(m.group(1));
        // Range / grouped citations are expanded by HandoverAi.validateReferences;
        // here also pick up range ends so their sources count as cited.
        Matcher groups = Pattern.compile("\\[([A-Z])(\\d+)\\s*[-–—~～至]\\s*([A-Z])?(\\d+)\\]").matcher(text == null ? "" : text);
        while (groups.find()) {
            try {
                int first = Integer.parseInt(groups.group(2));
                int last = Integer.parseInt(groups.group(4));
                if (last - first >= 0 && last - first <= 500) {
                    for (int i = first; i <= last; i++) out.add(groups.group(1) + i);
                }
            } catch (NumberFormatException ignored) { }
        }
        return out;
    }

    private static void checkForbiddenAndEnglish(String text) {
        String plain = CITATION.matcher(text).replaceAll("");
        if (FORBIDDEN.matcher(plain).find()) throw new Invalid("含确诊或新治疗建议表述");
        Matcher m = ENGLISH_TOKEN.matcher(plain);
        while (m.find()) {
            String token = m.group();
            if (token.length() < 2) continue;
            if (!ENGLISH_WHITELIST.contains(token.toLowerCase(Locale.ROOT))) {
                throw new Invalid("含英文字段名或未核对的英文表述");
            }
        }
    }

    private static void checkNumbers(String text, List<HandoverData.Source> cited) {
        String plain = CITATION.matcher(text).replaceAll("");
        StringBuilder corpus = new StringBuilder();
        for (HandoverData.Source s : cited) {
            if (s == null) continue;
            corpus.append(s.title == null ? "" : s.title).append('\n')
                    .append(s.text == null ? "" : s.text).append('\n')
                    .append(s.time == null ? "" : s.time).append('\n');
        }
        String normalizedCorpus = normalizeUnits(corpus.toString());
        Matcher m = NUMBER_UNIT.matcher(plain);
        while (m.find()) {
            String number = m.group(1);
            String unit = normalizeUnits(m.group(2));
            if (!numberWithUnitPresent(number, unit, normalizedCorpus)) {
                throw new Invalid("数字与单位在所引来源中找不到");
            }
        }
    }

    private static String normalizeUnits(String s) {
        return s.replaceAll("\\s+", "")
                .replace("毫升", "ml").replace("摄氏度", "℃").replace("°C", "℃").replace("°c", "℃")
                .replace("μ", "u").replace("µ", "u")
                .toLowerCase(Locale.ROOT);
    }

    private static boolean numberWithUnitPresent(String number, String unit, String corpus) {
        String intPart, fracPart = null;
        int dot = number.indexOf('.');
        if (dot >= 0) { intPart = number.substring(0, dot); fracPart = number.substring(dot + 1); }
        else intPart = number;
        intPart = intPart.replaceFirst("^0+(?=\\d)", "");
        StringBuilder pattern = new StringBuilder("(?<!\\d)").append(Pattern.quote(intPart));
        if (fracPart != null) {
            String frac = fracPart.replaceFirst("0+$", "");
            if (frac.isEmpty()) pattern.append("(?:\\.0+)?");
            else pattern.append("\\.").append(Pattern.quote(frac)).append("0*");
        } else {
            pattern.append("(?:\\.0+)?");
        }
        pattern.append(Pattern.quote(unit));
        return Pattern.compile(pattern.toString()).matcher(corpus).find();
    }
}
