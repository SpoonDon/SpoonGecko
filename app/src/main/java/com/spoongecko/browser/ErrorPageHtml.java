package com.spoongecko.browser;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Renders the page shown when a load fails. Pure Java (no Android classes) so
 * it can be unit-tested; ErrorPages decides WHAT to say, this decides HOW.
 *
 * Every piece of text that can come from outside (the failed URL, certificate
 * fields sent by the server) is HTML-escaped. The script below contains no
 * dynamic data at all.
 */
final class ErrorPageHtml {

    static final String HTTPS_BYPASS_SCHEME = "spoongecko-https-bypass";
    static final String HTTPS_BYPASS_PREFIX = HTTPS_BYPASS_SCHEME + "://proceed/";

    private ErrorPageHtml() {}

    /**
     * Distinct visual identity for each error category: inline SVG artwork,
     * subtle full-width ambient glow, accent color, and concise status badge.
     */
    enum VisualKind {
        OFFLINE(
                "NO CONNECTION",
                "#7DD3FC",
                "rgba(56,189,248,.16)",
                "rgba(56,189,248,.12)",
                "rgba(125,211,252,.34)",
                "<svg viewBox=\"0 0 48 48\" width=\"38\" height=\"38\" fill=\"none\" stroke=\"currentColor\" stroke-width=\"2.2\" stroke-linecap=\"round\" stroke-linejoin=\"round\" aria-hidden=\"true\">"
                        + "<path d=\"M7 18.5C12.5 13.8 18.2 11.5 24 11.5c3.5 0 7 .8 10.4 2.4\"/>"
                        + "<path d=\"M12.5 24.5c2.2-1.8 4.6-3 7.1-3.5\"/>"
                        + "<path d=\"M28.5 21c2.4.5 4.8 1.7 7 3.5\"/>"
                        + "<path d=\"M18.2 30.2a8.5 8.5 0 0 1 11.6 0\"/>"
                        + "<circle cx=\"24\" cy=\"35.5\" r=\"2\" fill=\"currentColor\" stroke=\"none\"/>"
                        + "<line x1=\"9\" y1=\"9\" x2=\"39\" y2=\"39\"/>"
                        + "</svg>",
                "pulse"),
        DNS_NOT_FOUND(
                "ADDRESS NOT FOUND",
                "#A5B4FC",
                "rgba(99,102,241,.18)",
                "rgba(99,102,241,.13)",
                "rgba(165,180,252,.34)",
                "<svg viewBox=\"0 0 48 48\" width=\"38\" height=\"38\" fill=\"none\" stroke=\"currentColor\" stroke-width=\"2.2\" stroke-linecap=\"round\" stroke-linejoin=\"round\" aria-hidden=\"true\">"
                        + "<circle cx=\"22\" cy=\"22\" r=\"13\" stroke-dasharray=\"4 3\"/>"
                        + "<ellipse cx=\"22\" cy=\"22\" rx=\"6\" ry=\"13\"/>"
                        + "<line x1=\"9.5\" y1=\"22\" x2=\"34.5\" y2=\"22\"/>"
                        + "<circle cx=\"34.5\" cy=\"34.5\" r=\"7\" fill=\"#0c0c14\" stroke=\"currentColor\"/>"
                        + "<path d=\"M32.4 32.8a2.3 2.3 0 0 1 4.4.8c0 1.4-2.3 1.7-2.3 3\"/>"
                        + "<circle cx=\"34.5\" cy=\"38.8\" r=\".9\" fill=\"currentColor\" stroke=\"none\"/>"
                        + "</svg>",
                "float"),
        TIMEOUT(
                "TIMED OUT",
                "#FCD34D",
                "rgba(245,158,11,.15)",
                "rgba(245,158,11,.12)",
                "rgba(252,211,77,.32)",
                "<svg viewBox=\"0 0 48 48\" width=\"38\" height=\"38\" fill=\"none\" stroke=\"currentColor\" stroke-width=\"2.2\" stroke-linecap=\"round\" stroke-linejoin=\"round\" aria-hidden=\"true\">"
                        + "<line x1=\"19\" y1=\"8\" x2=\"29\" y2=\"8\"/>"
                        + "<line x1=\"24\" y1=\"8\" x2=\"24\" y2=\"12.5\"/>"
                        + "<circle cx=\"24\" cy=\"26.5\" r=\"13.5\"/>"
                        + "<path d=\"M24 18.5v8l5.5 3.5\"/>"
                        + "<path d=\"M33.5 16.5l3-3\"/>"
                        + "<path d=\"M24 16v1.5\" opacity=\".55\"/>"
                        + "<path d=\"M24 35.5V37\" opacity=\".55\"/>"
                        + "</svg>",
                "tick"),
        CONNECTION_REFUSED(
                "CONNECTION REFUSED",
                "#FDBA74",
                "rgba(249,115,22,.16)",
                "rgba(249,115,22,.12)",
                "rgba(253,186,116,.34)",
                "<svg viewBox=\"0 0 48 48\" width=\"38\" height=\"38\" fill=\"none\" stroke=\"currentColor\" stroke-width=\"2.2\" stroke-linecap=\"round\" stroke-linejoin=\"round\" aria-hidden=\"true\">"
                        + "<rect x=\"10\" y=\"12\" width=\"28\" height=\"11\" rx=\"3\"/>"
                        + "<rect x=\"10\" y=\"27\" width=\"28\" height=\"11\" rx=\"3\"/>"
                        + "<circle cx=\"16\" cy=\"17.5\" r=\"1.3\" fill=\"currentColor\" stroke=\"none\"/>"
                        + "<circle cx=\"16\" cy=\"32.5\" r=\"1.3\" fill=\"currentColor\" stroke=\"none\"/>"
                        + "<line x1=\"22\" y1=\"17.5\" x2=\"32\" y2=\"17.5\" opacity=\".6\"/>"
                        + "<path d=\"M29 29.5l5 6M34 29.5l-5 6\"/>"
                        + "</svg>",
                "none"),
        CONNECTION_RESET(
                "CONNECTION DROPPED",
                "#67E8F9",
                "rgba(6,182,212,.15)",
                "rgba(6,182,212,.12)",
                "rgba(103,232,249,.32)",
                "<svg viewBox=\"0 0 48 48\" width=\"38\" height=\"38\" fill=\"none\" stroke=\"currentColor\" stroke-width=\"2.2\" stroke-linecap=\"round\" stroke-linejoin=\"round\" aria-hidden=\"true\">"
                        + "<path d=\"M19 29l-4 4a5.6 5.6 0 0 1-8-8l5-5a5.6 5.6 0 0 1 7.6-.3\"/>"
                        + "<path d=\"M29 19l4-4a5.6 5.6 0 0 1 8 8l-5 5a5.6 5.6 0 0 1-7.6.3\"/>"
                        + "<line x1=\"18\" y1=\"12\" x2=\"19.5\" y2=\"15.5\"/>"
                        + "<line x1=\"12\" y1=\"17.5\" x2=\"15.5\" y2=\"19\"/>"
                        + "<line x1=\"30\" y1=\"36\" x2=\"28.5\" y2=\"32.5\"/>"
                        + "<line x1=\"36\" y1=\"30.5\" x2=\"32.5\" y2=\"29\"/>"
                        + "</svg>",
                "pulse"),
        PORT_BLOCKED(
                "PORT BLOCKED",
                "#CBD5E1",
                "rgba(148,163,184,.16)",
                "rgba(148,163,184,.12)",
                "rgba(203,213,225,.30)",
                "<svg viewBox=\"0 0 48 48\" width=\"38\" height=\"38\" fill=\"none\" stroke=\"currentColor\" stroke-width=\"2.2\" stroke-linecap=\"round\" stroke-linejoin=\"round\" aria-hidden=\"true\">"
                        + "<circle cx=\"24\" cy=\"24\" r=\"14.5\"/>"
                        + "<line x1=\"14\" y1=\"14\" x2=\"34\" y2=\"34\"/>"
                        + "<rect x=\"19\" y=\"20\" width=\"10\" height=\"8\" rx=\"2\" opacity=\".7\"/>"
                        + "</svg>",
                "none"),
        CERT_ERROR(
                "CERTIFICATE ERROR",
                "#FCA5A5",
                "rgba(239,68,68,.18)",
                "rgba(239,68,68,.13)",
                "rgba(252,165,165,.36)",
                "<svg viewBox=\"0 0 48 48\" width=\"38\" height=\"38\" fill=\"none\" stroke=\"currentColor\" stroke-width=\"2.2\" stroke-linecap=\"round\" stroke-linejoin=\"round\" aria-hidden=\"true\">"
                        + "<path d=\"M24 7l14 5.5v10.5c0 9-6 15.2-14 18-8-2.8-14-9-14-18V12.5L24 7z\"/>"
                        + "<line x1=\"24\" y1=\"16.5\" x2=\"24\" y2=\"25.5\"/>"
                        + "<circle cx=\"24\" cy=\"30.8\" r=\"1.4\" fill=\"currentColor\" stroke=\"none\"/>"
                        + "</svg>",
                "pulse"),
        HSTS_ERROR(
                "STRICT SECURITY BLOCK",
                "#F87171",
                "rgba(220,38,38,.22)",
                "rgba(220,38,38,.15)",
                "rgba(248,113,113,.40)",
                "<svg viewBox=\"0 0 48 48\" width=\"38\" height=\"38\" fill=\"none\" stroke=\"currentColor\" stroke-width=\"2.2\" stroke-linecap=\"round\" stroke-linejoin=\"round\" aria-hidden=\"true\">"
                        + "<path d=\"M24 6.5l15 5.8v10.8c0 9.5-6.4 16-15 18.8-8.6-2.8-15-9.3-15-18.8V12.3L24 6.5z\"/>"
                        + "<rect x=\"18.5\" y=\"22\" width=\"11\" height=\"9\" rx=\"2\"/>"
                        + "<path d=\"M20.5 22v-2.6a3.5 3.5 0 0 1 7 0V22\"/>"
                        + "<line x1=\"14\" y1=\"13\" x2=\"34\" y2=\"34\" opacity=\".7\"/>"
                        + "</svg>",
                "none"),
        SSL_ERROR(
                "SECURE HANDSHAKE FAILED",
                "#C4B5FD",
                "rgba(139,92,246,.20)",
                "rgba(139,92,246,.14)",
                "rgba(196,181,253,.36)",
                "<svg viewBox=\"0 0 48 48\" width=\"38\" height=\"38\" fill=\"none\" stroke=\"currentColor\" stroke-width=\"2.2\" stroke-linecap=\"round\" stroke-linejoin=\"round\" aria-hidden=\"true\">"
                        + "<rect x=\"12\" y=\"21\" width=\"24\" height=\"17\" rx=\"4\"/>"
                        + "<path d=\"M17 21v-5a7 7 0 0 1 13.6-2.4\"/>"
                        + "<path d=\"M25 26.5l-3 4h4l-3 4\"/>"
                        + "</svg>",
                "none"),
        HTTPS_ONLY(
                "HTTPS-ONLY MODE",
                "#C8B6FF",
                "rgba(124,58,237,.22)",
                "rgba(124,58,237,.14)",
                "rgba(200,182,255,.36)",
                "<svg viewBox=\"0 0 48 48\" width=\"38\" height=\"38\" fill=\"none\" stroke=\"currentColor\" stroke-width=\"2.2\" stroke-linecap=\"round\" stroke-linejoin=\"round\" aria-hidden=\"true\">"
                        + "<rect x=\"12\" y=\"22\" width=\"24\" height=\"16\" rx=\"4\"/>"
                        + "<path d=\"M17 22v-5.5a7 7 0 0 1 14 0V22\" stroke-dasharray=\"3.5 3\"/>"
                        + "<path d=\"M24 27v6\"/>"
                        + "<path d=\"M21.2 29.8L24 27l2.8 2.8\"/>"
                        + "</svg>",
                "pulse"),
        LOCAL_NETWORK(
                "LOCAL NETWORK OFF",
                "#5EEAD4",
                "rgba(20,184,166,.16)",
                "rgba(20,184,166,.12)",
                "rgba(94,234,212,.34)",
                "<svg viewBox=\"0 0 48 48\" width=\"38\" height=\"38\" fill=\"none\" stroke=\"currentColor\" stroke-width=\"2.2\" stroke-linecap=\"round\" stroke-linejoin=\"round\" aria-hidden=\"true\">"
                        + "<rect x=\"10\" y=\"28\" width=\"28\" height=\"10\" rx=\"3\"/>"
                        + "<circle cx=\"16\" cy=\"33\" r=\"1.4\" fill=\"currentColor\" stroke=\"none\"/>"
                        + "<circle cx=\"22\" cy=\"33\" r=\"1.4\" fill=\"currentColor\" stroke=\"none\"/>"
                        + "<path d=\"M17 22c2-1.8 4.4-2.8 7-2.8s5 1 7 2.8\"/>"
                        + "<path d=\"M12.5 16.5c3.3-3 7.2-4.5 11.5-4.5s8.2 1.5 11.5 4.5\" stroke-dasharray=\"3.5 3\"/>"
                        + "<line x1=\"32\" y1=\"10\" x2=\"16\" y2=\"26\" opacity=\".8\"/>"
                        + "</svg>",
                "pulse"),
        GENERIC(
                "PAGE ERROR",
                "#CBD5E1",
                "rgba(148,163,184,.14)",
                "rgba(148,163,184,.10)",
                "rgba(203,213,225,.28)",
                "<svg viewBox=\"0 0 48 48\" width=\"38\" height=\"38\" fill=\"none\" stroke=\"currentColor\" stroke-width=\"2.2\" stroke-linecap=\"round\" stroke-linejoin=\"round\" aria-hidden=\"true\">"
                        + "<rect x=\"8\" y=\"10\" width=\"32\" height=\"28\" rx=\"5\"/>"
                        + "<line x1=\"8\" y1=\"18\" x2=\"40\" y2=\"18\"/>"
                        + "<circle cx=\"13.5\" cy=\"14\" r=\"1\" fill=\"currentColor\" stroke=\"none\"/>"
                        + "<circle cx=\"18\" cy=\"14\" r=\"1\" fill=\"currentColor\" stroke=\"none\"/>"
                        + "<circle cx=\"19\" cy=\"25\" r=\"1.4\" fill=\"currentColor\" stroke=\"none\"/>"
                        + "<circle cx=\"29\" cy=\"25\" r=\"1.4\" fill=\"currentColor\" stroke=\"none\"/>"
                        + "<path d=\"M18.5 32.5c1.6-2 3.5-2.8 5.5-2.8s3.9.8 5.5 2.8\"/>"
                        + "</svg>",
                "none");

        final String badge;
        final String accentHex;
        final String glowRgba;
        final String emblemBgRgba;
        final String emblemBorderRgba;
        final String svg;
        final String animClass;

        VisualKind(String badge, String accentHex, String glowRgba,
                   String emblemBgRgba, String emblemBorderRgba,
                   String svg, String animClass) {
            this.badge = badge;
            this.accentHex = accentHex;
            this.glowRgba = glowRgba;
            this.emblemBgRgba = emblemBgRgba;
            this.emblemBorderRgba = emblemBorderRgba;
            this.svg = svg;
            this.animClass = animClass;
        }
    }

    /** Everything the page shows. */
    static final class Model {
        VisualKind visual = VisualKind.GENERIC;   // distinct icon, badge, and ambient glow
        String title = "";                        // <title> and heading
        String failedUrl = "";                    // shown under the heading
        String lead = "";                         // main sentence
        final List<String> paragraphs = new ArrayList<>();
        final List<String> details = new ArrayList<>();   // monospace lines
        String altUrl;                            // optional "try the other scheme" link
        String altBypassUrl;                      // optional one-shot token URI for confirmed bypass
        String altLabel;
        String retryUrl;                          // optional exact URL for "Try again"
        boolean offerProceed;                     // certificate override button
        boolean proceedInAdvanced;                // tuck override behind collapsed Advanced section
        boolean proceedAllowRemember = true;      // false = temporary session-only exception
        String proceedHost = "";
        boolean confirmAlt;                       // require risk confirmation before following altUrl
        String confirmTitle = "";
        final List<String> confirmRisks = new ArrayList<>();
        String confirmActionLabel = "Open anyway";
        String infoTitle = "";                    // optional troubleshooting / info card
        final List<String> infoItems = new ArrayList<>();
    }

    static String render(Model m) {
        final VisualKind v = m.visual == null ? VisualKind.GENERIC : m.visual;
        final boolean hasSafeAlt = isSafeHttpUrl(m.altUrl);
        final boolean needAltConfirm = m.confirmAlt && hasSafeAlt;
        final boolean hasSafeBypass = needAltConfirm && isSafeHttpsBypassUrl(m.altBypassUrl);
        final boolean showConfirmModal = m.offerProceed || needAltConfirm;
        final StringBuilder h = new StringBuilder(8192);
        h.append("<!DOCTYPE html><html><head><meta charset=\"utf-8\">")
         .append("<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">")
         .append("<title>").append(escape(m.title)).append("</title><style>")
         .append(":root{--acc:").append(v.accentHex)
         .append(";--glow:").append(v.glowRgba)
         .append(";--ebg:").append(v.emblemBgRgba)
         .append(";--ebr:").append(v.emblemBorderRgba).append('}')
         .append("*{box-sizing:border-box}")
         .append("html{min-height:100%;background:#000}")
         .append("body{margin:0;min-height:100vh;background:#000;")
         .append("background-image:radial-gradient(ellipse 92% 48% at 50% 0%,var(--glow),transparent 72%);")
         .append("color:#ededf2;font:15.5px/1.52 sans-serif;padding:34px 20px 52px}")
         .append(".w{max-width:540px;margin:0 auto;animation:rise .28s cubic-bezier(.2,0,0,1) both}")
         .append(".hero{display:flex;align-items:center;gap:14px;margin:0 0 18px}")
         .append(".emb{width:64px;height:64px;flex:0 0 64px;border-radius:20px;display:flex;align-items:center;justify-content:center;")
         .append("color:var(--acc);background:var(--ebg);border:1px solid var(--ebr);")
         .append("box-shadow:0 0 28px var(--glow),inset 0 1px 0 rgba(255,255,255,.08)}")
         .append(".emb.pulse svg{animation:breathe 2.8s ease-in-out infinite}")
         .append(".emb.float svg{animation:bob 3.2s ease-in-out infinite}")
         .append(".emb.tick svg{animation:wobble 2.6s ease-in-out infinite}")
         .append(".bdg{display:inline-flex;align-items:center;padding:4px 10px;border-radius:999px;")
         .append("font-size:10.5px;font-weight:700;letter-spacing:.08em;color:var(--acc);")
         .append("background:var(--ebg);border:1px solid var(--ebr);margin-bottom:6px}")
         .append("h1{font-size:22px;line-height:1.25;margin:0;font-weight:650;color:#f7f7fa}")
         .append(".u{color:#9ca3af;word-break:break-all;font-size:13px;margin:0 0 14px;")
         .append("padding:7px 11px;border-radius:10px;background:rgba(255,255,255,.04);")
         .append("border:1px solid rgba(255,255,255,.08);font-family:monospace}")
         .append(".lead{font-size:16px;color:#f0f0f5;margin:10px 0 8px}")
         .append("p{margin:9px 0;color:#c7cbd4;font-size:14.5px}")
         .append(".d{background:rgba(14,14,20,.78);border:1px solid rgba(255,255,255,.10);border-radius:12px;padding:11px 13px;")
         .append("font:12px/1.55 monospace;color:#b4bac4;word-break:break-all;white-space:pre-wrap;margin:14px 0}")
         .append(".bx{background:rgba(16,16,22,.76);border:1px solid var(--ebr);border-radius:14px;")
         .append("padding:13px 15px;margin:14px 0}")
         .append(".bx h2{font-size:14px;margin:0 0 6px;color:#f5f5f7;font-weight:600}")
         .append(".bx ul{margin:0;padding-left:18px;color:#d0d3d8;font-size:13.5px;line-height:1.5}")
         .append(".bx li{margin:5px 0}")
         .append(".b{display:inline-block;margin:8px 8px 6px 0;padding:11px 20px;border-radius:22px;cursor:pointer;")
         .append("border:1px solid rgba(255,255,255,.16);background:rgba(255,255,255,.08);color:#f2f2f7;")
         .append("font:600 14.5px sans-serif;text-decoration:none;transition:transform .12s ease,background .15s ease}")
         .append(".b:active{transform:scale(.96)}")
         .append(".p{background:var(--acc);border-color:var(--acc);color:#08080c}")
         .append(".x{border-color:rgba(248,113,113,.55);color:#fca5a5;background:rgba(239,68,68,.12)}")
         .append(".b[disabled]{opacity:.45;cursor:not-allowed}")
         .append("details.adv{margin:14px 0;padding:11px 13px;border:1px solid rgba(255,255,255,.12);border-radius:12px;background:rgba(14,14,20,.78)}")
         .append("details.adv summary{cursor:pointer;color:#b4bac4;font-size:14px;font-weight:600;padding:2px 0}")
         .append("details.adv p{font-size:13.5px;color:#bdc1c6;margin:10px 0 8px}")
         .append("label{display:block;margin:14px 0 6px;color:#bdc1c6;font-size:14px}")
         .append("#e{color:#fca5a5;font-size:14px;margin:8px 0}")
         .append(".ov{position:fixed;inset:0;background:rgba(0,0,0,.78);display:flex;align-items:center;")
         .append("justify-content:center;padding:18px;z-index:20}")
         .append(".ov[hidden]{display:none}")
         .append(".md{width:100%;max-width:440px;max-height:90vh;overflow:auto;background:#0e0e14;")
         .append("border:1px solid rgba(255,255,255,.16);border-radius:18px;padding:18px 18px 14px}")
         .append(".md h2{font-size:18px;margin:0 0 8px;color:#f5f5f5;font-weight:600}")
         .append(".rk{margin:10px 0;padding-left:18px;color:#d0d3d8;font-size:13.5px;line-height:1.45}")
         .append(".rk li{margin:6px 0}")
         .append(".sc{font-size:12.5px;color:#9aa0a6;margin:10px 0 4px}")
         .append(".ack{display:flex;align-items:flex-start;gap:10px;margin:12px 0 14px;color:#e8e8e8;")
         .append("font-size:13.5px;cursor:pointer}")
         .append(".ack input{margin-top:3px;width:18px;height:18px;flex:0 0 auto}")
         .append(".mr{display:flex;gap:10px;margin-top:6px}")
         .append(".mr .b{flex:1;margin:0;text-align:center;padding:11px 12px;border-radius:12px;font-size:14px;font-weight:600}")
         .append(".mr .x{background:rgba(255,69,58,.14);border-color:rgba(255,69,58,.45);color:#ff6b6b}")
         .append("@keyframes rise{from{opacity:0;transform:translateY(8px)}to{opacity:1;transform:none}}")
         .append("@keyframes breathe{0%,100%{opacity:1}50%{opacity:.62}}")
         .append("@keyframes bob{0%,100%{transform:translateY(0)}50%{transform:translateY(-2.5px)}}")
         .append("@keyframes wobble{0%,100%{transform:rotate(0deg)}25%{transform:rotate(-5deg)}75%{transform:rotate(5deg)}}")
         .append("@media(prefers-reduced-motion:reduce){.w,.emb svg{animation:none!important}.b{transition:none}}")
         .append("</style></head><body><div class=\"w\">");

        // Distinct visual hero header (icon emblem + category badge + title)
        final String embCls = "none".equals(v.animClass) ? "emb" : "emb " + v.animClass;
        h.append("<div class=\"hero\">")
         .append("<div class=\"").append(embCls).append("\" data-kind=\"")
         .append(v.name()).append("\">").append(v.svg).append("</div>")
         .append("<div><div class=\"bdg\">").append(escape(v.badge)).append("</div>")
         .append("<h1>").append(escape(m.title)).append("</h1></div></div>");

        if (!m.failedUrl.isEmpty()) {
            h.append("<div class=\"u\">").append(escape(m.failedUrl)).append("</div>");
        }
        if (!m.lead.isEmpty()) h.append("<p class=\"lead\">").append(escape(m.lead)).append("</p>");
        for (String p : m.paragraphs) h.append("<p>").append(escape(p)).append("</p>");

        if (!m.infoItems.isEmpty()) {
            h.append("<div class=\"bx\">");
            if (m.infoTitle != null && !m.infoTitle.isEmpty()) {
                h.append("<h2>").append(escape(m.infoTitle)).append("</h2>");
            }
            h.append("<ul>");
            for (String item : m.infoItems) {
                h.append("<li>").append(escape(item)).append("</li>");
            }
            h.append("</ul></div>");
        }

        if (!m.details.isEmpty()) {
            h.append("<div class=\"d\">");
            for (int i = 0; i < m.details.size(); i++) {
                if (i > 0) h.append('\n');
                h.append(escape(m.details.get(i)));
            }
            h.append("</div>");
        }

        if (m.offerProceed) {
            if (m.proceedInAdvanced) {
                h.append("<details class=\"adv\"><summary>Advanced</summary>")
                 .append("<p>Only continue if you trust this website and understand that the connection "
                         + "couldn\u2019t be verified. This exception applies to the current session only.</p>");
            }
            if (m.proceedAllowRemember) {
                h.append("<label><input type=\"checkbox\" id=\"k\"> Remember this certificate for this device</label>");
            }
            h.append("<button type=\"button\" class=\"b x\" id=\"g\">Continue to ").append(escape(m.proceedHost))
             .append(m.proceedAllowRemember ? " (unsafe)</button>" : " for this session (unsafe)</button>")
             .append("<div id=\"e\" hidden></div>");
            if (m.proceedInAdvanced) {
                h.append("</details>");
            }
        }
        if (hasSafeAlt) {
            final String safeAlt = m.altUrl.trim();
            h.append("<a class=\"b\"").append(needAltConfirm ? " id=\"alt\"" : "")
             .append(" href=\"").append(escape(safeAlt)).append("\"");
            if (hasSafeBypass) {
                h.append(" data-bypass=\"").append(escape(m.altBypassUrl.trim())).append("\"");
            }
            h.append(">")
             .append(escape(m.altLabel == null ? safeAlt : m.altLabel)).append("</a>");
        }
        final boolean safeRetry = isSafeHttpUrl(m.retryUrl);
        if (safeRetry) {
            h.append("<a class=\"b p\" id=\"r\" href=\"").append(escape(m.retryUrl.trim()))
             .append("\">Try again</a></div>");
        } else {
            h.append("<button type=\"button\" class=\"b p\" id=\"r\">Try again</button></div>");
        }

        if (showConfirmModal) {
            final String cTitle = (m.confirmTitle == null || m.confirmTitle.isEmpty())
                    ? "Continue despite security risk?" : m.confirmTitle;
            final String cAction = (m.confirmActionLabel == null || m.confirmActionLabel.isEmpty())
                    ? "Open anyway" : m.confirmActionLabel;
            h.append("<div class=\"ov\" id=\"cfm\" hidden role=\"dialog\" aria-modal=\"true\" aria-labelledby=\"cfmt\">")
             .append("<div class=\"md\"><h2 id=\"cfmt\">").append(escape(cTitle)).append("</h2>")
             .append("<ul class=\"rk\">");
            if (m.confirmRisks.isEmpty()) {
                h.append("<li>The connection could not be verified as private or authentic.</li>")
                 .append("<li>Others on your network may be able to see or modify what you send.</li>")
                 .append("<li>Avoid entering passwords, payment details, or sensitive information.</li>");
            } else {
                for (String r : m.confirmRisks) {
                    h.append("<li>").append(escape(r)).append("</li>");
                }
            }
            h.append("</ul>")
             .append("<div class=\"sc\" id=\"cfms\" hidden></div>")
             .append("<label class=\"ack\"><input type=\"checkbox\" id=\"ack\">")
             .append("<span>I understand the risks and want to continue</span></label>")
             .append("<div class=\"mr\">")
             .append("<button type=\"button\" class=\"b\" id=\"cncl\">Go back</button>")
             .append("<button type=\"button\" class=\"b x\" id=\"ok\" disabled>")
             .append(escape(cAction)).append("</button>")
             .append("</div></div></div>");
        }

        // No dynamic data below this line.
        h.append("<script>");
        if (!safeRetry) {
            h.append("document.getElementById('r').addEventListener('click',function(){location.reload();});");
        }
        if (showConfirmModal) {
            h.append("var cfm=document.getElementById('cfm'),ack=document.getElementById('ack'),")
             .append("ok=document.getElementById('ok'),cncl=document.getElementById('cncl'),")
             .append("cfms=document.getElementById('cfms'),mode=null;")
             .append("function closeCfm(){cfm.hidden=true;mode=null;ack.checked=false;ok.disabled=true;}")
             .append("function openCfm(m){mode=m;ack.checked=false;ok.disabled=true;")
             .append("if(m==='cert'){var k=document.getElementById('k');")
             .append("cfms.textContent=(k&&k.checked)?'Scope: Remembered for this device.':'Scope: This session only.';")
             .append("cfms.hidden=false;}else{cfms.hidden=true;}")
             .append("cfm.hidden=false;}")
             .append("ack.addEventListener('change',function(){ok.disabled=!ack.checked;});")
             .append("cncl.addEventListener('click',closeCfm);")
             .append("cfm.addEventListener('click',function(ev){if(ev.target===cfm)closeCfm();});")
             .append("document.addEventListener('keydown',function(ev){if(ev.key==='Escape'&&!cfm.hidden)closeCfm();});");
        }
        if (m.offerProceed) {
            h.append("var g=document.getElementById('g'),e=document.getElementById('e');")
             .append("g.addEventListener('click',function(){e.hidden=true;openCfm('cert');});");
        }
        if (needAltConfirm) {
            h.append("var alt=document.getElementById('alt');")
             .append("alt.addEventListener('click',function(ev){ev.preventDefault();openCfm('alt');});");
        }
        if (showConfirmModal) {
            h.append("ok.addEventListener('click',function(){")
             .append("if(!ack.checked)return;")
             .append("var cur=mode;closeCfm();")
             .append("if(cur==='alt'){var a=document.getElementById('alt');if(a)location.href=a.getAttribute('data-bypass')||a.getAttribute('href');return;}")
             .append("if(cur==='cert'){var gBtn=document.getElementById('g'),err=document.getElementById('e');")
             .append("if(gBtn)gBtn.disabled=true;if(err)err.hidden=true;")
             .append("var k=document.getElementById('k');")
             .append("var temp=k?!k.checked:true;")
             .append("function fail(x){if(gBtn)gBtn.disabled=false;if(err){err.textContent='Couldn\\u2019t continue: '+(x&&x.message?x.message:x);err.hidden=false;}}")
             .append("try{")
             .append("if(typeof document.addCertException!=='function'){throw new Error('this browser build can\\u2019t override certificates');}")
             .append("document.addCertException(temp).then(function(){location.reload();},fail);")
             .append("}catch(x){fail(x);}}")
             .append("});");
        }
        h.append("</script></body></html>");
        return h.toString();
    }

    static boolean isSafeHttpUrl(String url) {
        if (url == null) return false;
        final String trimmed = url.trim();
        if (trimmed.isEmpty()) return false;
        for (int i = 0; i < trimmed.length(); i++) {
            final char c = trimmed.charAt(i);
            if (c <= 0x20 || c == 0x7F) return false;
        }
        final String lower = trimmed.toLowerCase(Locale.ROOT);
        return lower.startsWith("https://") || lower.startsWith("http://");
    }

    static boolean isSafeHttpsBypassUrl(String url) {
        if (url == null) return false;
        final String trimmed = url.trim();
        if (!trimmed.startsWith(HTTPS_BYPASS_PREFIX)) return false;
        final String token = trimmed.substring(HTTPS_BYPASS_PREFIX.length());
        if (token.length() != 32) return false;
        for (int i = 0; i < token.length(); i++) {
            final char c = token.charAt(i);
            final boolean isHex = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f');
            if (!isHex) return false;
        }
        return true;
    }

    static String escape(String s) {
        if (s == null) return "";
        final StringBuilder out = new StringBuilder(s.length() + 16);
        for (int i = 0; i < s.length(); i++) {
            final char c = s.charAt(i);
            switch (c) {
                case '&':  out.append("&amp;");  break;
                case '<':  out.append("&lt;");   break;
                case '>':  out.append("&gt;");   break;
                case '"':  out.append("&quot;"); break;
                case '\'': out.append("&#39;");  break;
                default:   out.append(c);
            }
        }
        return out.toString();
    }
}
