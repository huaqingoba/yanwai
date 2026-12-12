package dev.jev.wechatmood.report

import org.json.JSONObject

/** One self-contained interaction for both WebViews and downloaded documents. */
internal object ReportEvidenceHtml {
    fun id(value: String): String {
        val escaped = ReportHtml.escape(value)
        return """<span class="evidence-id" data-msg-id="$escaped" role="button" tabindex="0" aria-haspopup="dialog" title="长按查看原文">#$escaped</span>"""
    }

    fun render(data: JSONObject): String {
        val messages = data.optJSONObject("evidence_messages")
        // Field presence distinguishes old reports from reports with an empty or incomplete snapshot map.
        val payload = JSONObject().put("supported", data.has("evidence_messages")).put("items", messages ?: JSONObject())
        // JSON strings handle quotes/newlines; escaping '<' also prevents mixed-case closing tags and HTML comments.
        val json = payload.toString().replace("<", "\\u003c").replace(">", "\\u003e")
            .replace("&", "\\u0026").replace("\u2028", "\\u2028").replace("\u2029", "\\u2029")
        return """<script type="application/json" id="evidence-data">$json</script>
<div class="evidence-overlay" id="evidence-overlay" hidden>
  <div class="evidence-dialog" role="dialog" aria-modal="true" aria-labelledby="evidence-title" aria-describedby="evidence-text">
    <div class="evidence-heading"><h2 id="evidence-title">消息原文</h2><button type="button" id="evidence-close" aria-label="关闭">×</button></div>
    <p id="evidence-meta"></p><p id="evidence-text"></p><p id="evidence-truncated" hidden>已截断（仅保存前 300 字）</p>
  </div>
</div>
<script id="evidence-interaction">$script</script>"""
    }

    const val css = """
        .evidence-id{white-space:nowrap;cursor:pointer;user-select:none;-webkit-user-select:none;-webkit-touch-callout:none}
        .evidence-id:focus-visible{outline:2px solid currentColor;outline-offset:2px}
        .evidence-overlay[hidden]{display:none!important}
        .evidence-overlay{position:fixed;inset:0;z-index:1000;display:flex;align-items:flex-end;justify-content:center;background:rgba(0,0,0,.5)}
        .evidence-dialog{box-sizing:border-box;width:100%;max-height:80vh;overflow-y:auto;overscroll-behavior:contain;
          padding:20px 20px calc(20px + env(safe-area-inset-bottom));border:1px solid var(--evidence-line,var(--line));
          border-radius:18px 18px 0 0;background:var(--evidence-bg,var(--card));color:var(--evidence-ink,var(--ink));
          font:normal .875rem/1.65 system-ui,sans-serif;box-shadow:0 8px 40px rgba(0,0,0,.25);text-align:left;overflow-wrap:anywhere}
        .evidence-heading{display:flex;align-items:center;justify-content:space-between;gap:12px}
        .evidence-heading h2{margin:0;font-size:1rem;font-weight:650}
        #evidence-close{flex-shrink:0;display:block;margin:0;padding:0;width:36px;height:36px;border:0;border-radius:8px;
          font:normal 24px/1 system-ui,sans-serif;background:transparent;color:inherit;cursor:pointer}
        #evidence-meta,#evidence-truncated{margin:8px 0 0;color:var(--evidence-muted,var(--muted));font-size:.75rem}
        #evidence-text{margin:12px 0 0;white-space:pre-wrap;user-select:text;-webkit-user-select:text}
        @media(min-width:640px){.evidence-overlay{align-items:center;padding:24px}.evidence-dialog{max-width:560px;border-radius:18px}}
    """

    private const val script = """
(function () {
'use strict';
var overlay = document.getElementById('evidence-overlay');
var closeButton = document.getElementById('evidence-close');
var title = document.getElementById('evidence-title');
var meta = document.getElementById('evidence-meta');
var body = document.getElementById('evidence-text');
var truncated = document.getElementById('evidence-truncated');
var evidence = {};
try { evidence = JSON.parse(document.getElementById('evidence-data').textContent) || {}; } catch (error) {}
var messages = evidence.items || {};
var unavailableText = evidence.supported === false ? '这份报告生成较早，重新生成后才能查看消息原文' : '这条消息的原文未保存在报告中';
var press = null;
var ignoreMouseUntil = 0;
var previousFocus = null;
function reference(target) { return target && target.closest ? target.closest('.evidence-id') : null; }
function cancel() { press = null; }
function timestamp(time) {
  if (typeof time !== 'number' || time <= 0) return '';
  var date = new Date(time);
  if (!isFinite(date.getTime())) return '';
  function pad(value) { return String(value).padStart(2, '0'); }
  return date.getFullYear() + '-' + pad(date.getMonth() + 1) + '-' + pad(date.getDate()) + ' ' +
    pad(date.getHours()) + ':' + pad(date.getMinutes()) + ':' + pad(date.getSeconds());
}
function show(node) {
  cancel();
  var id = node.getAttribute('data-msg-id');
  var message = Object.prototype.hasOwnProperty.call(messages, id) ? messages[id] : null;
  title.textContent = '消息原文 #' + id;
  meta.textContent = '';
  truncated.hidden = true;
  if (message && typeof message.text === 'string') {
    var time = timestamp(message.time);
    meta.textContent = (typeof message.speaker === 'string' && message.speaker.trim() ? message.speaker : '未知说话人') +
      (time ? ' · ' + time : '');
    body.textContent = message.text || '这条消息没有可用文字。';
    truncated.hidden = message.truncated !== true;
  } else {
    body.textContent = unavailableText;
  }
  previousFocus = document.activeElement;
  overlay.hidden = false;
  closeButton.focus({preventScroll:true});
}
function close() {
  overlay.hidden = true;
  cancel();
  if (previousFocus && previousFocus.focus) previousFocus.focus({preventScroll:true});
}
function begin(node, point, kind) {
  cancel();
  if (!node || !overlay.hidden) return;
  press = {node:node, x:point.clientX, y:point.clientY, time:Date.now(), kind:kind};
}
function moved(point) {
  var dx = point.clientX - press.x;
  var dy = point.clientY - press.y;
  return dx * dx + dy * dy >= 100;
}
function move(point, kind) { if (press && press.kind === kind && moved(point)) cancel(); }
function end(point, kind) {
  if (!press || press.kind !== kind) return;
  var current = press;
  var trigger = !moved(point) && Date.now() - current.time >= 400;
  cancel();
  if (trigger) show(current.node);
}
document.addEventListener('touchstart', function (event) {
  ignoreMouseUntil = Date.now() + 1000;
  if (event.touches.length !== 1) { cancel(); return; }
  begin(reference(event.target), event.touches[0], 'touch');
}, {passive:true});
document.addEventListener('touchmove', function (event) {
  if (event.touches.length !== 1) cancel(); else move(event.touches[0], 'touch');
}, {passive:true});
document.addEventListener('touchend', function (event) {
  ignoreMouseUntil = Date.now() + 1000;
  if (event.touches.length || event.changedTouches.length !== 1) cancel(); else end(event.changedTouches[0], 'touch');
}, {passive:true});
document.addEventListener('touchcancel', cancel, {passive:true});
document.addEventListener('mousedown', function (event) {
  if (Date.now() < ignoreMouseUntil || event.button !== 0) return;
  begin(reference(event.target), event, 'mouse');
});
document.addEventListener('mousemove', function (event) { move(event, 'mouse'); });
document.addEventListener('mouseup', function (event) { if (event.button === 0) end(event, 'mouse'); });
document.addEventListener('scroll', cancel, true);
window.addEventListener('blur', cancel);
document.addEventListener('contextmenu', function (event) { if (reference(event.target)) event.preventDefault(); });
overlay.addEventListener('click', function (event) { if (event.target === overlay) close(); });
closeButton.addEventListener('click', close);
document.addEventListener('keydown', function (event) {
  if (!overlay.hidden) {
    if (event.key === 'Escape') { event.preventDefault(); close(); }
    if (event.key === 'Tab') { event.preventDefault(); closeButton.focus({preventScroll:true}); }
  } else if ((event.key === 'Enter' || event.key === ' ') && reference(event.target)) {
    event.preventDefault(); show(reference(event.target));
  }
});
}());
    """
}
