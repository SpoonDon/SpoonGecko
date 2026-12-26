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

    private ErrorPageHtml() {}

    /** Everything the page shows. */
    static final class Model {
        String title = "";                        // <title> and heading
        String failedUrl = "";                    // shown under the heading
        String lead = "";                         // main sentence
        final List<String> paragraphs = new ArrayList<>();
        final List<String> details = new ArrayList<>();   // monospace lines
        String altUrl;                            // optional "try the other scheme" link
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
        final boolean hasSafeAlt = isSafeHttpUrl(m.altUrl);
        final boolean needAltConfirm = m.confirmAlt && hasSafeAlt;
        final boolean showConfirmModal = m.offerProceed || needAltConfirm;
        final StringBuilder h = new StringBuilder(6144);
        h.append("<!DOCTYPE html><html><head><meta charset=\"utf-8\">")
         .append("<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">")
         .append("<title>").append(escape(m.title)).append("</title><style>")
         .append("*{box-sizing:border-box}")
         .append("body{margin:0;background:#000;color:#e8e8e8;font:16px/1.5 sans-serif;padding:24px 20px 48px}")
         .append(".w{max-width:560px;margin:0 auto}")
         .append("h1{font-size:22px;margin:8px 0 4px;font-weight:600}")
         .append(".u{color:#9aa0a6;word-break:break-all;font-size:14px;margin:0 0 14px}")
         .append("p{margin:10px 0}")
         .append(".d{background:#121212;border:1px solid #2a2a2a;border-radius:10px;padding:10px 12px;")
         .append("font:12px/1.55 monospace;color:#bdc1c6;word-break:break-all;white-space:pre-wrap;margin:14px 0}")
         .append(".bx{background:#0e0e12;border:1px solid rgba(255,255,255,.12);border-radius:12px;")
         .append("padding:12px 14px;margin:14px 0}")
         .append(".bx h2{font-size:14px;margin:0 0 6px;color:#f5f5f5;font-weight:600}")
         .append(".bx ul{margin:0;padding-left:18px;color:#d0d3d8;font-size:13.5px;line-height:1.5}")
         .append(".bx li{margin:5px 0}")
         .append(".b{display:inline-block;margin:6px 8px 6px 0;padding:11px 18px;border-radius:22px;cursor:pointer;")
         .append("border:1px solid #3c4043;background:#1e1e1e;color:#e8e8e8;font:15px sans-serif;text-decoration:none}")
         .append(".p{background:#8ab4f8;border-color:#8ab4f8;color:#000}")
         .append(".x{border-color:#f28b82;color:#f28b82;background:#000}")
         .append(".b[disabled]{opacity:.45;cursor:not-allowed}")
         .append("details.adv{margin:14px 0;padding:10px 12px;border:1px solid #2a2a2a;border-radius:10px;background:#0d0d10}")
         .append("details.adv summary{cursor:pointer;color:#9aa0a6;font-size:14px;font-weight:600;padding:2px 0}")
         .append("details.adv p{font-size:13.5px;color:#bdc1c6;margin:10px 0 8px}")
         .append("label{display:block;margin:14px 0 6px;color:#bdc1c6;font-size:14px}")
         .append("#e{color:#f28b82;font-size:14px;margin:8px 0}")
         .append(".ov{position:fixed;inset:0;background:rgba(0,0,0,.78);display:flex;align-items:center;")
         .append("justify-content:center;padding:18px;z-index:20}")
         .append(".ov[hidden]{display:none}")
         .append(".md{width:100%;max-width:440px;max-height:90vh;overflow:auto;background:#0e0e12;")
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
         .append("</style></head><body><div class=\"w\">");

        h.append("<h1>").append(escape(m.title)).append("</h1>");
        if (!m.failedUrl.isEmpty()) {
            h.append("<div class=\"u\">").append(escape(m.failedUrl)).append("</div>");
        }
        if (!m.lead.isEmpty()) h.append("<p>").append(escape(m.lead)).append("</p>");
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
             .append(" href=\"").append(escape(safeAlt)).append("\">")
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
             .append("if(cur==='alt'){var a=document.getElementById('alt');if(a)location.href=a.getAttribute('href');return;}")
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
