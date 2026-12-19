package com.potaperper.wereadtv.ui

import android.annotation.SuppressLint
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.AdapterView
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.TextView
import com.potaperper.wereadtv.model.Book
import com.potaperper.wereadtv.model.Chapter
import com.potaperper.wereadtv.model.ChapterContent
import com.potaperper.wereadtv.tts.EdgeTtsPlayer
import com.potaperper.wereadtv.util.LocalProgress
import com.potaperper.wereadtv.util.Theme
import org.json.JSONObject
import org.json.JSONTokener

/**
 * 阅读器：WebView + CSS 多栏分页（并兼容 Chromium < 87 / 老旧电视 WebView 的自动竖向分页兜底）。
 * 每一栏即一页，浏览器保证只在行边界换栏，杜绝半行字；
 * 顶栏为浮层（不挤压正文）；目录书名独立置顶。
 */
class ReaderView(
    private val activity: MainActivity,
    private val book: Book,
    private val onBackToShelf: () -> Unit,
) : FrameLayout(activity) {

    companion object {
        private val SAFE_FONT_NAME = Regex("^[a-zA-Z0-9._-]+$")
        private const val MAX_RENDER_CRASH_RETRIES = 3

        private fun pageHtml(bg: Int, fg: Int) = """
<!DOCTYPE html>
<html><head><meta charset='utf-8'>
<meta name='viewport' content='width=device-width, initial-scale=1, maximum-scale=1, user-scalable=no'>
<style id='chapter-style'></style>
<style id='wr-base-style'>
html,body{margin:0;padding:0;background:${Theme.toHex(bg)};width:100%;height:100%;overflow:hidden;}
#viewport{position:fixed;top:0;right:0;bottom:0;left:0;width:100%;height:100%;overflow:hidden;}
@font-face{font-family:'WC-Serif';src:url('https://wc-reader.local/fonts/noto_serif_sc.woff2');}
@font-face{font-family:'WC-Sans';src:url('https://wc-reader.local/fonts/noto_sans_sc.woff2');}
@font-face{font-family:'WC-Kai';src:url('https://wc-reader.local/fonts/lxgw_wenkai.woff2');}
@font-face{font-family:'WC-XiHei';src:url('https://wc-reader.local/fonts/lxgw_xihei.woff2');}
@font-face{font-family:'WC-Yozai';src:url('https://wc-reader.local/fonts/yozai.woff2');}
@font-face{font-family:'WC-Glow';src:url('https://wc-reader.local/fonts/glow_sans.woff2');}
@font-face{font-family:'WC-Smiley';src:url('https://wc-reader.local/fonts/smiley_sans.woff2');}
#pager{
  width:100%;height:100%;box-sizing:border-box;
  color:${Theme.toHex(fg)};
  font-size:24px;line-height:1.8;
  -webkit-column-fill:auto;
  column-fill:auto;
  overflow-wrap:break-word;
  word-wrap:break-word;
  transform:translateX(0);
}
#pager img{max-width:100%!important;max-height:calc(100vh - 80px)!important;height:auto!important;margin:0.5em auto;border-radius:4px;}
#pager svg,#pager table,#pager pre{max-width:100%!important;}
#pager a{color:#4a90d9;text-decoration:none;}
/* 脚注标记：纯上标彩色数字（无方框），注释内容通过长按 OK / 顶栏“注释”查看 */
#pager sup.wr-note{font-size:0.68em;line-height:1;color:#3a7bd5;vertical-align:super;margin:0 1px;font-weight:normal;}
/* 章尾注释块：默认隐藏，统一从注释面板查看 */
#pager p.ft,#pager div.ft{display:none!important;}
/* 连续滚动模式：取消多栏，按正常文档流纵向滚动 */
html.wr-scroll, html.wr-scroll body{height:auto!important;overflow-y:auto!important;overflow-x:hidden!important;}
html.wr-scroll #viewport{position:static!important;top:auto!important;right:auto!important;bottom:auto!important;left:auto!important;width:auto!important;height:auto!important;overflow:visible!important;}
html.wr-scroll #pager{columns:auto!important;-webkit-column-count:auto!important;column-count:auto!important;-webkit-column-width:auto!important;column-width:auto!important;height:auto!important;width:auto!important;transform:none!important;transition:none!important;}
html.wr-pdf #pager img{max-height:none!important;}
/* 朗读当前句高亮：半透明底色，深色/浅色主题都可见 */
#pager .wr-tts-hl{background:rgba(255,196,35,.42)!important;border-radius:3px;box-shadow:0 0 0 1px rgba(255,196,35,.25);}
</style>
<script>
window.__page = 0;
window.__totalPages = 1;
window.__themeBg = '${Theme.toHex(bg)}';
window.__themeFg = '${Theme.toHex(fg)}';
window.__marginPx = 72;
window.__marginYPx = 44;
window.__marginTopPx = 44;
window.__marginBottomPx = 44;
window.__instant = false;
window.__scrollMode = false;
window.__twoColumn = false;
window.__pdfMode = false;
window.__autoRaf = 0;
window.__vPaged = false;
window.__vStep = 1;
window.__forceVPaged = false;
window.__renderSeq = 0;
window.__imgTimeout = 0;
window.__imgRelayoutTimer = 0;
window.__resizeTimer = 0;
window.__configReady = false;
window.__hasContent = false;

function pagerEl(){ return document.getElementById('pager'); }
function viewportEl(){ return document.getElementById('viewport'); }

function viewportSize(){
  var w = window.innerWidth || (document.documentElement ? document.documentElement.clientWidth : 0) || 0;
  var h = window.innerHeight || (document.documentElement ? document.documentElement.clientHeight : 0) || 0;
  return { w: w, h: h };
}

function matchesClosest(el, sel){
  var cur = el;
  while (cur && cur.nodeType === 1) {
    var fn = cur.matches || cur.webkitMatchesSelector || cur.msMatchesSelector;
    if (fn && fn.call(cur, sel)) return true;
    cur = cur.parentElement;
  }
  return false;
}

function effectiveMargins(w, h){
  var m = Math.max(0, Math.min(window.__marginPx, Math.floor(w * 0.22)));
  var mt = Math.max(0, Math.min(window.__marginTopPx, Math.floor(h * 0.3)));
  var mb = Math.max(0, Math.min(window.__marginBottomPx, Math.floor(h * 0.3)));
  return { m: m, mt: mt, mb: mb };
}

function clearPagerColumnInline(pager){
  var props = [
    'width', 'height', 'padding-left', 'padding-right', 'padding-top', 'padding-bottom',
    'column-count', '-webkit-column-count',
    'column-width', '-webkit-column-width',
    'column-gap', '-webkit-column-gap',
    'column-fill', '-webkit-column-fill',
    'transform', '-webkit-transform', 'transition', '-webkit-transition'
  ];
  for (var i = 0; i < props.length; i++) pager.style.removeProperty(props[i]);
}

function notifyLayoutChanged(){
  try {
    if (window.AndroidBridge && AndroidBridge.onLayoutChanged) {
      AndroidBridge.onLayoutChanged(window.__totalPages, window.__renderSeq);
    }
  } catch(e){}
}

/** 多栏布局：列宽自适应；双栏/单栏均保证平移步长精确等于一屏宽度。极端老旧内核自动降级为竖向分页 */
function relayout(){
  if (window.__scrollMode) return;
  var pager = pagerEl();
  if (!pager) return;
  var sz = viewportSize();
  var w = sz.w;
  var h = sz.h;
  if (w <= 0 || h <= 0) return;

  var mg = effectiveMargins(w, h);
  var m = mg.m, mt = mg.mt, mb = mg.mb;
  var useTwoCol = !!window.__twoColumn && (w - 4 * m) >= 320;
  var gap = 2 * m;

  pager.style.setProperty('box-sizing', 'border-box', 'important');
  pager.style.setProperty('width', w + 'px', 'important');
  pager.style.setProperty('height', h + 'px', 'important');
  pager.style.setProperty('padding-left', m + 'px', 'important');
  pager.style.setProperty('padding-right', m + 'px', 'important');
  pager.style.setProperty('padding-top', mt + 'px', 'important');
  pager.style.setProperty('padding-bottom', mb + 'px', 'important');

  if (window.__forceVPaged) {
    pager.style.removeProperty('column-count');
    pager.style.removeProperty('-webkit-column-count');
    pager.style.removeProperty('column-width');
    pager.style.removeProperty('-webkit-column-width');
    pager.style.removeProperty('column-gap');
    pager.style.removeProperty('-webkit-column-gap');
  } else {
    pager.style.setProperty('column-gap', gap + 'px', 'important');
    pager.style.setProperty('-webkit-column-gap', gap + 'px', 'important');
    pager.style.setProperty('column-fill', 'auto', 'important');
    pager.style.setProperty('-webkit-column-fill', 'auto', 'important');
    if (useTwoCol) {
      pager.style.setProperty('column-count', '2', 'important');
      pager.style.setProperty('-webkit-column-count', '2', 'important');
      pager.style.setProperty('column-width', 'auto', 'important');
      pager.style.setProperty('-webkit-column-width', 'auto', 'important');
    } else {
      var colw = Math.max(120, w - 2 * m);
      pager.style.setProperty('column-count', '1', 'important');
      pager.style.setProperty('-webkit-column-count', '1', 'important');
      pager.style.setProperty('column-width', colw + 'px', 'important');
      pager.style.setProperty('-webkit-column-width', colw + 'px', 'important');
    }
  }

  // 强制同步重排并测量
  var _force = pager.offsetHeight;
  var sw = pager.scrollWidth || w;
  var sh = pager.scrollHeight || h;

  if (window.__forceVPaged || (sw <= w + 4 && sh > h + 24)) {
    window.__vPaged = true;
    window.__vStep = Math.max(100, h - mt - mb);
    window.__totalPages = Math.max(1, Math.ceil(Math.max(0, sh - h - 4) / window.__vStep) + 1);
  } else {
    window.__vPaged = false;
    window.__vStep = h;
    var pages = Math.ceil((sw - 2) / w);
    window.__totalPages = (isFinite(pages) && pages >= 1) ? pages : 1;
  }

  console.log('PAGER_DBG ' + JSON.stringify({
    w: w, h: h, m: m, twoCol: useTwoCol, vPaged: window.__vPaged,
    scrollW: sw, scrollH: sh, total: window.__totalPages, page: window.__page,
    textLen: (pager.textContent || '').length
  }));
}

function updateHud(){
  var hud = document.getElementById('hud');
  if (hud) hud.textContent = (window.__page + 1) + ' / ' + window.__totalPages;
}

function applyTransform(pager, x, y, smooth){
  var tr = smooth ? 'transform .22s ease-out' : 'none';
  pager.style.transition = tr;
  pager.style.webkitTransition = smooth ? '-webkit-transform .22s ease-out' : 'none';
  var val = (y !== 0) ? ('translateY(' + y + 'px)') : ('translateX(' + x + 'px)');
  pager.style.transform = val;
  pager.style.webkitTransform = val;
}

function goTo(p, instant){
  if (window.__scrollMode) return;
  relayout();
  var total = Math.max(1, window.__totalPages || 1);
  window.__page = Math.max(0, Math.min(p, total - 1));
  var pager = pagerEl();
  if (!pager) return;
  var sz = viewportSize();
  var smooth = (instant === true) ? false : !window.__instant;
  if (window.__vPaged) {
    var maxShift = Math.max(0, (pager.scrollHeight || sz.h) - sz.h);
    var offsetY = -Math.min(window.__page * window.__vStep, maxShift);
    applyTransform(pager, 0, offsetY, smooth);
  } else {
    var offsetX = -window.__page * sz.w;
    applyTransform(pager, offsetX, 0, smooth);
  }
  if (window.scrollX !== 0 || window.scrollY !== 0) window.scrollTo(0, 0);
  updateHud();
}

window.tryNext = function(){
  if (window.__scrollMode) return false;
  relayout();
  if (window.__page >= window.__totalPages - 1) return false;
  goTo(window.__page + 1);
  return true;
};
window.tryPrev = function(){
  if (window.__scrollMode) return false;
  relayout();
  if (window.__page <= 0) return false;
  goTo(window.__page - 1);
  return true;
};
window.gotoLast = function(){ relayout(); goTo(window.__totalPages - 1, true); };
window.gotoFraction = function(f){
  relayout();
  var p = Math.round((window.__totalPages - 1) * Math.max(0, Math.min(1, f)));
  goTo(p, true);
};
window.pageInfo = function(){ return window.__page + ',' + window.__totalPages; };

function textOffsetOf(root, node, offset){
  var walker = document.createTreeWalker(root, NodeFilter.SHOW_TEXT, null, false);
  var acc = 0, n;
  while ((n = walker.nextNode())) {
    if (n === node) return acc + offset;
    acc += n.nodeValue.length;
  }
  return -1;
}

/** 取从某个字符偏移开始到本章结尾的纯文本（供 TTS 朗读） */
window.textFromOffset = function(offset){
  var pager = pagerEl();
  if (!pager) return '';
  var walker = document.createTreeWalker(pager, NodeFilter.SHOW_TEXT, null, false);
  var acc = 0, out = '', n;
  while ((n = walker.nextNode())) {
    var len = n.nodeValue.length;
    var el = n.parentElement;
    if (el && matchesClosest(el, 'p.ft, div.ft, sup.wr-note')) { acc += len; continue; }
    if (acc + len > offset) {
      var st = Math.max(0, offset - acc);
      out += n.nodeValue.substring(st);
      var p = n.parentNode;
      if (p && /^(P|DIV|H1|H2|H3|H4|LI|BLOCKQUOTE|BR)$/.test(p.nodeName)) out += '\n';
    }
    acc += len;
  }
  return out;
};

/** 将 capturePosition 的原始文本偏移换算为 TTS 构建映射表中的游标位置 */
window.setTtsCursorFromRawOffset = function(rawOffset){
  var pager = pagerEl();
  if (!pager || rawOffset <= 0) { window.__ttsCursor = 0; return; }
  var walker = document.createTreeWalker(pager, NodeFilter.SHOW_TEXT, null, false);
  var rawAcc = 0, ttsAcc = 0, n;
  while ((n = walker.nextNode())) {
    var len = n.nodeValue.length;
    var el = n.parentElement;
    var skipped = el && matchesClosest(el, 'p.ft, div.ft, sup.wr-note');
    if (rawAcc + len > rawOffset) {
      if (!skipped) ttsAcc += Math.max(0, rawOffset - rawAcc);
      break;
    }
    rawAcc += len;
    if (!skipped) {
      ttsAcc += len;
      var p = n.parentNode;
      if (p && /^(P|DIV|H1|H2|H3|H4|LI|BLOCKQUOTE|BR)$/.test(p.nodeName)) ttsAcc += 1;
    }
  }
  window.__ttsCursor = ttsAcc;
};

/* 记录当前页/当前滚动位置左上角第一个字符在整章文本中的偏移 */
window.capturePosition = function(){
  var pager = pagerEl();
  var off = -1;
  var percent = 0;
  if (!pager) return '-1,0';
  try {
    var sz = viewportSize();
    var mg = effectiveMargins(sz.w, sz.h);
    if (window.__scrollMode) {
      var r0 = document.caretRangeFromPoint ? document.caretRangeFromPoint(mg.m + 6, mg.mt + 10) : null;
      if (r0 && pager.contains(r0.startContainer)) {
        off = textOffsetOf(pager, r0.startContainer, r0.startOffset);
      }
      var max0 = document.body.scrollHeight - sz.h;
      percent = max0 > 0 ? Math.max(0, Math.min(100, window.scrollY * 100 / max0)) : 0;
    } else {
      var page = window.__page;
      percent = window.__totalPages > 1 ? page * 100 / (window.__totalPages - 1) : 0;
      var prevT = pager.style.transform;
      var prevTr = pager.style.transition;
      if (window.__vPaged) {
        var maxShift = Math.max(0, (pager.scrollHeight || sz.h) - sz.h);
        applyTransform(pager, 0, -Math.min(page * window.__vStep, maxShift), false);
      } else {
        applyTransform(pager, -page * sz.w, 0, false);
      }
      var xs = [mg.m + 6, mg.m + 24];
      var ys = [mg.mt + 6, mg.mt + 20, mg.mt + 40, mg.mt + 70, mg.mt + 110];
      for (var yi = 0; yi < ys.length && off < 0; yi++) {
        for (var xi = 0; xi < xs.length && off < 0; xi++) {
          var r = document.caretRangeFromPoint ? document.caretRangeFromPoint(xs[xi], ys[yi]) : null;
          if (r && pager.contains(r.startContainer)) {
            off = textOffsetOf(pager, r.startContainer, r.startOffset);
          }
        }
      }
      if (off < 0) {
        var totalChars = (pager.textContent || '').length;
        if (window.__totalPages > 1 && totalChars > 0) {
          off = Math.round(totalChars * page / (window.__totalPages - 1));
        }
      }
      pager.style.transform = prevT;
      pager.style.webkitTransform = prevT;
      pager.style.transition = prevTr;
    }
  } catch(e) {}
  return off + ',' + percent;
};

/* 按字符偏移恢复位置（排版变化后仍能回到同一段） */
window.restorePosition = function(offset, percent){
  var pager = pagerEl();
  if (!pager) return 0;
  var sz = viewportSize();
  var mg = effectiveMargins(sz.w, sz.h);
  if (window.__scrollMode) {
    var y = -1;
    if (offset >= 0) {
      try {
        var w0 = document.createTreeWalker(pager, NodeFilter.SHOW_TEXT, null, false);
        var a0 = 0, n0 = null, nn;
        while ((nn = w0.nextNode())) {
          if (a0 + nn.nodeValue.length >= offset) { n0 = nn; break; }
          a0 += nn.nodeValue.length;
        }
        if (n0) {
          var lo = Math.max(0, Math.min(offset - a0, n0.nodeValue.length));
          var le = Math.min(lo + 1, n0.nodeValue.length);
          var rr = document.createRange();
          rr.setStart(n0, lo); rr.setEnd(n0, le);
          var rect0 = rr.getBoundingClientRect();
          if (rect0 && (rect0.height > 0 || rect0.width > 0 || lo === le)) {
            y = rect0.top + window.scrollY;
          }
        }
      } catch(e) {}
    }
    if (y >= 0) {
      window.scrollTo(0, Math.max(0, y - mg.mt));
    } else if (percent > 0) {
      var mx = Math.max(0, document.body.scrollHeight - sz.h);
      window.scrollTo(0, mx * percent / 100);
    } else {
      window.scrollTo(0, 0);
    }
    window.updateCharsPerScreen();
    return 0;
  }

  relayout();
  var page = -1;
  if (offset >= 0) {
    try {
      var walker = document.createTreeWalker(pager, NodeFilter.SHOW_TEXT, null, false);
      var acc = 0, node = null, n;
      while ((n = walker.nextNode())) {
        if (acc + n.nodeValue.length >= offset) { node = n; break; }
        acc += n.nodeValue.length;
      }
      if (node && node.nodeValue.length > 0) {
        var localOff = Math.max(0, Math.min(offset - acc, node.nodeValue.length - 1));
        var range = document.createRange();
        range.setStart(node, localOff);
        range.setEnd(node, Math.min(localOff + 1, node.nodeValue.length));
        var prevT = pager.style.transform;
        var prevTr = pager.style.transition;
        applyTransform(pager, 0, 0, false);
        var rect = range.getBoundingClientRect();
        pager.style.transform = prevT;
        pager.style.webkitTransform = prevT;
        pager.style.transition = prevTr;
        if (rect && (rect.width > 0 || rect.height > 0)) {
          if (window.__vPaged) {
            page = Math.floor(Math.max(0, rect.top - mg.mt) / window.__vStep + 0.001);
          } else {
            page = Math.floor((rect.left - mg.m) / sz.w + 0.001);
          }
        }
      }
    } catch(e) {}
  }
  if (page < 0) {
    page = percent > 0 ? Math.round((window.__totalPages - 1) * percent / 100) : 0;
  }
  page = Math.max(0, Math.min(page, window.__totalPages - 1));
  goTo(page, true);
  return page;
};

/** 同步一次性初始化全部排版与主题配置（onPageFinished 调用，绝不触发 capture/restore 竞态） */
window.initConfig = function(cfg){
  if (!cfg) return;
  var pager = pagerEl();
  if (!pager) return;
  if (typeof cfg.fontPx === 'number') pager.style.fontSize = cfg.fontPx + 'px';
  if (typeof cfg.lineHeight === 'number') pager.style.lineHeight = cfg.lineHeight;
  if (typeof cfg.marginPx === 'number') window.__marginPx = cfg.marginPx;
  if (typeof cfg.marginTopPx === 'number') {
    window.__marginTopPx = cfg.marginTopPx;
    window.__marginYPx = cfg.marginTopPx;
  }
  if (typeof cfg.marginBottomPx === 'number') window.__marginBottomPx = cfg.marginBottomPx;
  if (typeof cfg.instant === 'boolean') window.__instant = cfg.instant;
  if (typeof cfg.twoColumn === 'boolean') window.__twoColumn = cfg.twoColumn;
  if (typeof cfg.pdfMode === 'boolean') {
    window.__pdfMode = cfg.pdfMode;
    document.documentElement.classList.toggle('wr-pdf', cfg.pdfMode);
  }
  if (typeof cfg.scrollMode === 'boolean') {
    window.__scrollMode = cfg.scrollMode;
    document.documentElement.classList.toggle('wr-scroll', cfg.scrollMode);
    if (!cfg.scrollMode) window.stopAutoScroll();
    else clearPagerColumnInline(pager);
  }
  if (cfg.bg) window.__themeBg = cfg.bg;
  if (cfg.fg) {
    window.__themeFg = cfg.fg;
    pager.style.color = cfg.fg;
  }
  var st = document.getElementById('wr-font');
  if (!st) { st = document.createElement('style'); st.id = 'wr-font'; document.head.appendChild(st); }
  var css = '';
  if (cfg.fontFamily) css += '#pager, #pager *{font-family:' + cfg.fontFamily + ' !important;}';
  if (cfg.bold) css += '#pager, #pager *{font-weight:700 !important;}';
  st.textContent = css;
  pager.style.fontFamily = cfg.fontFamily || '';

  applyShellOverride();
  if (!window.__scrollMode) {
    relayout();
  } else {
    pager.style.paddingLeft = window.__marginPx + 'px';
    pager.style.paddingRight = window.__marginPx + 'px';
    pager.style.paddingTop = window.__marginTopPx + 'px';
    pager.style.paddingBottom = window.__marginBottomPx + 'px';
  }
  window.__configReady = true;
};

window.setZoom = function(fontPx, offset, percent){
  var pager = pagerEl();
  if (!pager) return;
  pager.style.fontSize = fontPx + 'px';
  requestAnimationFrame(function(){ requestAnimationFrame(function(){
    restorePosition(offset, percent);
    window.updateCharsPerScreen();
    notifyLayoutChanged();
  }); });
};
window.setFontFamily = function(family, bold, offset, percent){
  var pager = pagerEl();
  if (!pager) return;
  var st = document.getElementById('wr-font');
  if (!st) { st = document.createElement('style'); st.id = 'wr-font'; document.head.appendChild(st); }
  var css = '';
  if (family) css += '#pager, #pager *{font-family:' + family + ' !important;}';
  if (bold) css += '#pager, #pager *{font-weight:700 !important;}';
  st.textContent = css;
  pager.style.fontFamily = family || '';
  requestAnimationFrame(function(){ requestAnimationFrame(function(){
    restorePosition(offset, percent);
    window.updateCharsPerScreen();
    notifyLayoutChanged();
  }); });
};
window.setLayoutPrefs = function(lhRatio, marginPx, marginTopPx, marginBottomPx, instant, offset, percent){
  var pager = pagerEl();
  if (!pager) return;
  pager.style.lineHeight = lhRatio;
  window.__marginPx = marginPx;
  window.__marginTopPx = marginTopPx;
  window.__marginBottomPx = marginBottomPx;
  window.__marginYPx = marginTopPx;
  pager.style.setProperty('padding-left', marginPx + 'px', 'important');
  pager.style.setProperty('padding-right', marginPx + 'px', 'important');
  pager.style.setProperty('padding-top', marginTopPx + 'px', 'important');
  pager.style.setProperty('padding-bottom', marginBottomPx + 'px', 'important');
  window.__instant = instant;
  requestAnimationFrame(function(){ requestAnimationFrame(function(){
    restorePosition(offset, percent);
    window.updateCharsPerScreen();
    notifyLayoutChanged();
  }); });
};
window.setTheme = function(bg, fg){
  window.__themeBg = bg;
  window.__themeFg = fg;
  applyShellOverride();
  var pager = pagerEl();
  if (pager) {
    pager.style.color = fg;
    pager.style.setProperty('background-color', bg, 'important');
  }
};
window.updateCharsPerScreen = function(){
  var p = pagerEl();
  if (!p) return;
  var t = (p.innerText || '').length;
  var h = p.scrollHeight || 1;
  var vh = viewportSize().h || 1;
  window.__charsPerScreen = Math.max(1, t * vh / h);
};
window.setTwoColumn = function(on, offset, percent){
  window.__twoColumn = !!on;
  if (window.__scrollMode) return;
  relayout();
  if (offset >= 0 || percent > 0) restorePosition(offset, percent);
  else goTo(window.__page || 0, true);
  notifyLayoutChanged();
};
window.setPdfMode = function(on){
  window.__pdfMode = !!on;
  document.documentElement.classList.toggle('wr-pdf', !!on);
  applyShellOverride();
};

/* ---------- 朗读当前句高亮 ---------- */
window.__ttsCursor = 0;
window.__ttsHl = null;
window.clearTtsHighlight = function(){
  var hl = window.__ttsHl;
  if (hl && hl.parentNode) {
    var p = hl.parentNode;
    while (hl.firstChild) p.insertBefore(hl.firstChild, hl);
    p.removeChild(hl);
    try { p.normalize(); } catch(e) {}
  }
  window.__ttsHl = null;
};
window.resetTtsHighlight = function(){
  window.clearTtsHighlight();
  window.__ttsCursor = 0;
};
window.__ttsBuildMap = function(){
  var pager = pagerEl();
  var walker = document.createTreeWalker(pager, NodeFilter.SHOW_TEXT, null, false);
  var text = '', map = [], n;
  while ((n = walker.nextNode())) {
    var len = n.nodeValue.length;
    var el = n.parentElement;
    if (el && matchesClosest(el, 'p.ft, div.ft, sup.wr-note')) continue;
    for (var i = 0; i < len; i++) { text += n.nodeValue.charAt(i); map.push([n, i]); }
    var p = n.parentNode;
    if (p && /^(P|DIV|H1|H2|H3|H4|LI|BLOCKQUOTE|BR)$/.test(p.nodeName)) {
      text += '\n'; map.push([n, len]);
    }
  }
  return { text: text, map: map };
};
window.highlightTts = function(chunk){
  window.clearTtsHighlight();
  if (!chunk) return;
  try {
    var pager = pagerEl();
    if (!pager) return;
    var built = window.__ttsBuildMap();
    var text = built.text, map = built.map;
    var idx = text.indexOf(chunk, window.__ttsCursor || 0);
    if (idx < 0) idx = text.indexOf(chunk);
    if (idx < 0) return;
    window.__ttsCursor = idx + chunk.length;
    var end = idx + chunk.length;
    if (!map[idx] || !map[end - 1]) return;
    var sn = map[idx][0], so = map[idx][1];
    var en = map[end - 1][0], eo = map[end - 1][1] + 1;
    var range = document.createRange();
    range.setStart(sn, Math.min(so, sn.nodeValue.length));
    range.setEnd(en, Math.min(eo, en.nodeValue.length));
    var span = document.createElement('span');
    span.className = 'wr-tts-hl';
    try {
      range.surroundContents(span);
    } catch (e2) {
      span.appendChild(range.extractContents());
      range.insertNode(span);
    }
    window.__ttsHl = span;
    var sz = viewportSize();
    if (window.__scrollMode) {
      var rs = span.getBoundingClientRect();
      if (rs.top < 8 || rs.bottom > sz.h - 8) {
        try { span.scrollIntoView({ block: 'center' }); }
        catch(e3) { try { span.scrollIntoView(true); } catch(e4) {} }
      }
    } else {
      relayout();
      var mg = effectiveMargins(sz.w, sz.h);
      var prevT = pager.style.transform;
      var prevTr = pager.style.transition;
      applyTransform(pager, 0, 0, false);
      var r = span.getBoundingClientRect();
      pager.style.transform = prevT;
      pager.style.webkitTransform = prevT;
      pager.style.transition = prevTr;
      var targetPage = window.__page;
      if (window.__vPaged) {
        targetPage = Math.floor(Math.max(0, r.top - mg.mt) / window.__vStep + 0.001);
      } else {
        targetPage = Math.floor((r.left - mg.m) / sz.w + 0.001);
      }
      targetPage = Math.max(0, Math.min(targetPage, window.__totalPages - 1));
      if (targetPage !== window.__page) {
        goTo(targetPage, false);
        notifyLayoutChanged();
      } else if (window.scrollX !== 0 || window.scrollY !== 0) {
        window.scrollTo(0, 0);
      }
    }
  } catch (e) {}
};

window.setScrollMode = function(on){
  window.__scrollMode = !!on;
  document.documentElement.classList.toggle('wr-scroll', !!on);
  var pager = pagerEl();
  if (!on) window.stopAutoScroll();
  if (on && pager) {
    clearPagerColumnInline(pager);
    pager.style.setProperty('padding-left', window.__marginPx + 'px', 'important');
    pager.style.setProperty('padding-right', window.__marginPx + 'px', 'important');
    pager.style.setProperty('padding-top', window.__marginTopPx + 'px', 'important');
    pager.style.setProperty('padding-bottom', window.__marginBottomPx + 'px', 'important');
  }
  applyShellOverride();
  if (!on) {
    if (window.__hasContent) {
      relayout();
      goTo(window.__page || 0, true);
    }
  } else {
    window.scrollTo(0, 0);
    window.updateCharsPerScreen();
  }
};

window.startAutoScroll = function(basePx, targetCps, adaptive){
  window.stopAutoScroll();
  if (!window.__scrollMode) return;
  window.__autoBasePx = basePx;
  window.__autoCps = targetCps;
  window.__autoAdaptive = !!adaptive;
  window.updateCharsPerScreen();
  var maxStart = document.body.scrollHeight - viewportSize().h;
  if (maxStart <= 2) {
    try { AndroidBridge.onScrollChapterEnd(); } catch(e){}
    return;
  }
  var last = (window.performance && performance.now) ? performance.now() : Date.now();
  var acc = 0;
  var lastCalc = 0;
  var px = basePx;
  function step(t){
    if (!window.__scrollMode || !window.__autoBasePx) return;
    var now = (typeof t === 'number') ? t : ((window.performance && performance.now) ? performance.now() : Date.now());
    var dt = Math.min(0.1, Math.max(0, (now - last) / 1000));
    last = now;
    if (window.__autoAdaptive) {
      if (now - lastCalc > 800) {
        lastCalc = now;
        px = window.__autoCps / Math.max(1, window.__charsPerScreen) * (viewportSize().h || 720);
      }
    } else {
      px = window.__autoBasePx;
    }
    acc += px * dt;
    if (acc >= 1) {
      var d = Math.floor(acc);
      acc -= d;
      window.scrollBy(0, d);
    }
    var max = document.body.scrollHeight - viewportSize().h;
    if (max > 0 && window.scrollY >= max - 2) {
      window.stopAutoScroll();
      try { AndroidBridge.onScrollChapterEnd(); } catch(e){}
      return;
    }
    window.__autoRaf = requestAnimationFrame(step);
  }
  window.__autoRaf = requestAnimationFrame(step);
};
window.stopAutoScroll = function(){
  if (window.__autoRaf) { cancelAnimationFrame(window.__autoRaf); window.__autoRaf = 0; }
};
window.scrollPage = function(dir){
  window.scrollBy(0, dir * (viewportSize().h || 720) * 0.85);
};
window.scrollPageSmooth = function(dir, ratio){
  var step = (viewportSize().h || 720) * (ratio || 0.9);
  try {
    window.scrollBy({top: dir * step, left: 0, behavior: 'smooth'});
  } catch(e) {
    window.scrollBy(0, dir * step);
  }
};
window.atScrollBottom = function(){
  return window.scrollY + (viewportSize().h || 720) >= document.body.scrollHeight - 6;
};
window.atScrollTop = function(){
  return window.scrollY <= 3;
};
window.scrollPageInfo = function(ratio){
  var vh = viewportSize().h || 720;
  var step = Math.max(1, vh * (ratio || 0.9));
  var max = Math.max(0, document.body.scrollHeight - vh);
  var total = Math.max(1, Math.ceil(max / step) + 1);
  var page = Math.min(total, Math.floor(window.scrollY / step) + 1);
  return page + ',' + total;
};
window.scrollLines = function(dir, lines){
  var p = pagerEl();
  var lh = 36;
  try { lh = parseFloat(getComputedStyle(p).lineHeight) || 36; } catch(e) {}
  window.scrollBy(0, dir * lines * lh);
};
window.scrollPercent = function(){
  var max = Math.max(0, document.body.scrollHeight - (viewportSize().h || 720));
  return max > 0 ? Math.min(100, Math.max(0, window.scrollY * 100 / max)) : 0;
};

window.loadChapterContent = function(bodyHtml, styleHtml, seq){
  window.__rawBody = bodyHtml;
  window.__rawStyle = styleHtml;
  window.__renderSeq = (typeof seq === 'number') ? seq : (window.__renderSeq + 1);
  renderCurrent(window.__renderSeq);
};

function renderCurrent(seq){
  var pager = pagerEl();
  if (!pager) return;
  if (window.__imgTimeout) { clearTimeout(window.__imgTimeout); window.__imgTimeout = 0; }
  if (window.__imgRelayoutTimer) { clearTimeout(window.__imgRelayoutTimer); window.__imgRelayoutTimer = 0; }
  window.stopAutoScroll();
  pager.style.visibility = 'hidden';
  var style = document.getElementById('chapter-style');
  if (!style) { style = document.createElement('style'); style.id = 'chapter-style'; document.head.appendChild(style); }
  style.textContent = window.__rawStyle || '';
  pager.innerHTML = window.__rawBody || '';
  resolveAssets(pager);
  extractNotes(pager, seq);
  applyShellOverride();
  window.__page = 0;
  window.__hasContent = true;
  try { if (window.resetTtsHighlight) window.resetTtsHighlight(); } catch(e){}
  requestAnimationFrame(function(){ requestAnimationFrame(function(){
    if (seq !== window.__renderSeq) return;
    if (window.__scrollMode) {
      window.scrollTo(0, 0);
      window.updateCharsPerScreen();
      window.__totalPages = 1;
      pager.style.visibility = 'visible';
      try { AndroidBridge.onRendered(1, seq); } catch(e){}
      return;
    }
    goTo(0, true);
    pager.style.visibility = 'visible';
    try { AndroidBridge.onRendered(window.__totalPages, seq); } catch(e){}
  });});
}

function scheduleImgRelayout(seq){
  if (window.__imgRelayoutTimer) clearTimeout(window.__imgRelayoutTimer);
  window.__imgRelayoutTimer = setTimeout(function(){
    if (seq !== window.__renderSeq || window.__scrollMode) return;
    relayout();
    goTo(window.__page, true);
    notifyLayoutChanged();
  }, 150);
}

/** 提取脚注：① img.qqreader-footnote（行内图片注释）② a.fr + p.ft（章尾锚点注释） */
function extractNotes(root, seq){
  var imgs = root.querySelectorAll('img');
  var n = 0;
  for (var i = 0; i < imgs.length; i++) {
    var im = imgs[i];
    var cls = im.getAttribute('class') || '';
    var alt = im.getAttribute('alt') || '';
    var src = im.getAttribute('src') || '';
    var isFootnote = cls.indexOf('footnote') >= 0 || (alt.length > 30 && src.indexOf('note') >= 0);
    if (isFootnote && alt) {
      n++;
      var sup = document.createElement('sup');
      sup.className = 'wr-note';
      sup.textContent = '' + n;
      if (im.parentNode) im.parentNode.replaceChild(sup, im);
    } else {
      im.addEventListener('error', function(){ this.style.display = 'none'; });
      im.addEventListener('load', function(){ scheduleImgRelayout(seq); });
      if (im.complete && im.naturalWidth === 0) im.style.display = 'none';
    }
  }
  var fts = root.querySelectorAll('p.ft, div.ft');
  for (var f = 0; f < fts.length; f++) {
    var ft = fts[f];
    var a = ft.querySelector('a');
    var num = a ? (a.textContent || '').replace(/[^0-9]/g, '') : '';
    ft.style.display = 'none';
    if (!num) num = '' + (f + 1);
    ft.setAttribute('data-wr-note', num);
  }
  var frs = root.querySelectorAll('a.fr');
  for (var j = 0; j < frs.length; j++) {
    var fr = frs[j];
    var t = (fr.textContent || '').replace(/[^0-9]/g, '') || (j + 1);
    var s2 = document.createElement('sup');
    s2.className = 'wr-note';
    s2.textContent = '' + t;
    if (fr.parentNode) fr.parentNode.replaceChild(s2, fr);
  }
  window.__imgTimeout = setTimeout(function(){
    if (seq !== window.__renderSeq) return;
    var rest = root.querySelectorAll('img');
    var hasVisibleImg = false;
    for (var k = 0; k < rest.length; k++) {
      var r = rest[k];
      if (!r.complete || r.naturalWidth === 0) { r.style.display = 'none'; }
      else if (r.style.display !== 'none') { hasVisibleImg = true; }
    }
    if (!hasVisibleImg && (root.textContent || '').trim().length === 0) {
      root.innerHTML = '<p style="text-align:center;opacity:.6;margin-top:38vh;">本章为图片内容，加载失败</p>';
    }
    if (!window.__scrollMode) {
      goTo(window.__page, true);
      notifyLayoutChanged();
    }
  }, 1500);
}

function applyShellOverride(){
  var bg = window.__themeBg || '#161616';
  var de = document.documentElement;
  de.style.setProperty('background', bg, 'important');
  de.style.setProperty('margin', '0', 'important');
  de.style.setProperty('padding', '0', 'important');
  de.style.setProperty('width', '100%', 'important');
  var b = document.body;
  if (b) {
    b.style.setProperty('background', bg, 'important');
    b.style.setProperty('margin', '0', 'important');
    b.style.setProperty('padding', '0', 'important');
    b.style.setProperty('width', '100%', 'important');
  }
  var vp = viewportEl();
  var pager = pagerEl();
  if (pager) {
    pager.style.setProperty('background-color', bg, 'important');
    if (window.__themeFg) pager.style.color = window.__themeFg;
  }
  var th = document.getElementById('wr-theme-bg');
  if (!th) { th = document.createElement('style'); th.id = 'wr-theme-bg'; document.head.appendChild(th); }
  th.textContent =
    '#pager, #pager *:not(img):not(.wr-tts-hl){background-color:transparent !important;}' +
    '#pager .wr-tts-hl{background-color:rgba(255,196,35,.42) !important;}';
  if (window.__scrollMode) {
    de.style.setProperty('overflow-y', 'auto', 'important');
    de.style.setProperty('overflow-x', 'hidden', 'important');
    de.style.setProperty('height', 'auto', 'important');
    if (b) {
      b.style.setProperty('overflow-y', 'visible', 'important');
      b.style.setProperty('height', 'auto', 'important');
    }
    if (vp) {
      vp.style.setProperty('position', 'static', 'important');
      vp.style.setProperty('top', 'auto', 'important');
      vp.style.setProperty('right', 'auto', 'important');
      vp.style.setProperty('bottom', 'auto', 'important');
      vp.style.setProperty('left', 'auto', 'important');
      vp.style.setProperty('width', 'auto', 'important');
      vp.style.setProperty('height', 'auto', 'important');
      vp.style.setProperty('overflow', 'visible', 'important');
    }
  } else {
    de.style.setProperty('overflow', 'hidden', 'important');
    de.style.setProperty('height', '100%', 'important');
    if (b) {
      b.style.setProperty('overflow', 'hidden', 'important');
      b.style.setProperty('height', '100%', 'important');
    }
    if (vp) {
      vp.style.setProperty('position', 'fixed', 'important');
      vp.style.setProperty('top', '0', 'important');
      vp.style.setProperty('right', '0', 'important');
      vp.style.setProperty('bottom', '0', 'important');
      vp.style.setProperty('left', '0', 'important');
      vp.style.setProperty('width', '100%', 'important');
      vp.style.setProperty('height', '100%', 'important');
      vp.style.setProperty('overflow', 'hidden', 'important');
    }
    window.scrollTo(0, 0);
  }
}

function resolveAssets(root){
  var base = 'https://res.weread.qq.com/wrepub/';
  var tags = root.querySelectorAll('img');
  for (var i = 0; i < tags.length; i++) fixSrc(tags[i], base);
  var links = root.querySelectorAll('link[href]');
  for (var i = 0; i < links.length; i++) {
    if (links[i].parentNode) links[i].parentNode.removeChild(links[i]);
  }
}
function fixSrc(el, base){
  var src = el.getAttribute('src') || '';
  if (!src || src.indexOf('http') === 0 || src.indexOf('data:') === 0) return;
  if (src.indexOf('/') === 0) { el.setAttribute('src', 'https://weread.qq.com' + src); return; }
  el.setAttribute('src', base + src.split('/').pop());
}

window.addEventListener('resize', function(){
  if (window.__resizeTimer) clearTimeout(window.__resizeTimer);
  window.__resizeTimer = setTimeout(function(){
    if (!window.__hasContent || window.__scrollMode) return;
    var pos = (window.capturePosition() || '-1,0').split(',');
    var off = parseInt(pos[0], 10);
    var pct = parseFloat(pos[1]);
    if (isNaN(off)) off = -1;
    if (isNaN(pct)) pct = 0;
    relayout();
    window.restorePosition(off, pct);
    notifyLayoutChanged();
  }, 120);
});
</script>
</head><body>
<div id='viewport'><div id='pager'></div></div>
</body></html>
""".trimIndent()
    }

    private val contentWrap: FrameLayout
    private var webView: WebView
    private var webViewAttached = true
    private var webViewRenderCrashes = 0

    private val topBar: FrameLayout
    private val topBarHint: TextView
    private val titleText: TextView
    private val hudTopLeft: TextView
    private val hudTopRight: TextView
    private val hudBottomLeft: TextView
    private val hudBottomRight: TextView
    private val fastJumpBanner: TextView
    private val catalogOverlay: FrameLayout
    private val catalogList: ListView
    private val catalogAdapter = CatalogAdapter()
    private val catalogTitle: TextView
    private val notesOverlay: FrameLayout
    private val notesList: ListView
    private val notesAdapter = NotesAdapter()
    private val notesDetail: FrameLayout
    private val notesDetailText: TextView
    private val notesScroll: ScrollView
    private var notes: List<Pair<Int, String>> = emptyList()
    private val loadingText: TextView
    private val mainHandler = Handler(Looper.getMainLooper())

    private var chapters: List<Chapter> = emptyList()
    private var currentChapterIdx = 0
    private var hasLoadedAnyChapter = false
    private var contentFormat = "epub"
    private var pageLoaded = false
    private var pendingContent: Triple<String, String, Int>? = null

    private var loadSeq = 0
    fun currentLoadSeq(): Int = loadSeq

    /** 跨章返回时：加载上一章后自动跳到该章最后一页 */
    private var pendingLastPage = false

    /** PDF 手动翻页：向前翻到章首时，加载上一章后滚到底部 */
    private var pendingBottom = false

    /** 打开章节后要恢复的字符偏移/章节百分比 */
    private var pendingOffset = -1
    private var pendingPercent = 0f

    /** 最近一次捕获的阅读位置（用于退出时同步保存） */
    private var lastOffset = -1
    private var lastPercent = 0f
    private var lastLocalSaveAt = 0L

    /** 章节与翻页加载锁，杜绝连续按键基于旧 DOM 误跳章 */
    private var chapterLoading = false
    private var pageTurnInFlight = false
    private var lastPageTurnAt = 0L

    /** 遥控器按键状态机（方向键 & 中心键独立维护） */
    private val dirKeyController = RemoteKeyController()
    private val centerKeyController = RemoteKeyController()

    /** 目录快速跳跃模式 */
    private var catalogFastMode = false
    private var catalogHoldAt = 0L
    private var catalogFastLastAt = 0L

    /** 四角信息的时钟 */
    private val clockRunnable = object : Runnable {
        override fun run() {
            if (released) return
            refreshHud()
            mainHandler.postDelayed(this, 30_000)
        }
    }

    /** 定期保存本地进度（防止进程被系统回收时丢位置） */
    private val autoSaveRunnable = object : Runnable {
        override fun run() {
            if (released) return
            if (hasLoadedAnyChapter && currentChapter() != null) {
                saveLocalPosition(force = true)
            }
            mainHandler.postDelayed(this, 20_000)
        }
    }

    /** 顶栏显示时刻 */
    private var topBarShownAt = 0L

    /** 顶栏按钮，用于循环移焦点 */
    private var topBarFocusables: List<TextView> = emptyList()
    private var ttsButton: TextView? = null
    private lateinit var ttsStatus: TextView
    private var ttsAudioStarted = false
    private val ttsWatchdog = object : Runnable {
        override fun run() {
            if (released) return
            if (ttsReading && !ttsAudioStarted) {
                stopTts()
                activity.showToast("语音合成超时，请检查网络或稍后重试")
            }
        }
    }

    private fun resetKeyControllers() {
        dirKeyController.reset()
        centerKeyController.reset()
    }

    private fun evalJs(js: String, cb: ((String?) -> Unit)? = null) {
        if (released || !webViewAttached) return
        try {
            webView.evaluateJavascript(js) { raw ->
                if (!released) cb?.invoke(raw)
            }
        } catch (_: Exception) {
        }
    }

    private fun moveTopBarFocus(dir: Int) {
        val list = topBarFocusables
        if (list.isEmpty()) return
        val idx = list.indexOfFirst { it.hasFocus() }
        val next = when {
            idx < 0 -> 0
            else -> (idx + dir + list.size) % list.size
        }
        list[next].requestFocus()
    }

    /** 根据当前可见浮层恢复正确焦点 */
    fun restoreFocus() {
        if (released) return
        when {
            notesDetail.visibility == VISIBLE -> notesScroll.requestFocus()
            notesOverlay.visibility == VISIBLE -> notesList.requestFocus()
            catalogOverlay.visibility == VISIBLE -> catalogList.requestFocus()
            topBar.visibility == VISIBLE -> {
                val f = topBar.findFocus()
                if (f != null) f.requestFocus() else topBarFocusables.firstOrNull()?.requestFocus()
            }
            else -> webView.requestFocus()
        }
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (!hasWindowFocus) {
            resetKeyControllers()
            catalogHoldAt = 0L
        }
    }

    override fun onDetachedFromWindow() {
        resetKeyControllers()
        catalogHoldAt = 0L
        super.onDetachedFromWindow()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (released) return false
        val action = event.action
        if (action != KeyEvent.ACTION_DOWN && action != KeyEvent.ACTION_UP) return true

        if (notesOverlay.visibility == VISIBLE) {
            if (action == KeyEvent.ACTION_DOWN) {
                if (event.keyCode == KeyEvent.KEYCODE_BACK) {
                    resetKeyControllers()
                    dirKeyController.swallowNextUp(event.keyCode)
                    dismissNotes()
                    return true
                }
                if (notesDetail.visibility == VISIBLE) {
                    when (event.keyCode) {
                        KeyEvent.KEYCODE_DPAD_UP -> {
                            notesScroll.smoothScrollBy(0, -notesScrollStep()); return true
                        }
                        KeyEvent.KEYCODE_DPAD_DOWN -> {
                            notesScroll.smoothScrollBy(0, notesScrollStep()); return true
                        }
                        KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> return true
                    }
                }
            }
            return super.dispatchKeyEvent(event)
        }

        if (catalogOverlay.visibility == VISIBLE) {
            if (event.keyCode == KeyEvent.KEYCODE_BACK && action == KeyEvent.ACTION_DOWN) {
                resetKeyControllers()
                if (catalogFastMode) {
                    exitCatalogFastMode()
                } else {
                    dirKeyController.swallowNextUp(event.keyCode)
                    toggleCatalog(false)
                }
                return true
            }
            if (event.keyCode == KeyEvent.KEYCODE_DPAD_UP || event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
                if (action == KeyEvent.ACTION_DOWN) {
                    handleCatalogDirection(event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN)
                } else {
                    catalogHoldAt = 0L
                }
                return true
            }
            return super.dispatchKeyEvent(event)
        }

        if (topBar.visibility == VISIBLE) {
            if (action == KeyEvent.ACTION_UP) return true
            when (event.keyCode) {
                KeyEvent.KEYCODE_BACK -> {
                    resetKeyControllers()
                    if (Theme.backKeyExits(activity)) {
                        exitReader()
                    } else {
                        hideTopBar()
                    }
                    return true
                }
                KeyEvent.KEYCODE_MENU -> {
                    resetKeyControllers()
                    activity.showThemePanel()
                    return true
                }
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_UP -> {
                    moveTopBarFocus(-1); return true
                }
                KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_DOWN -> {
                    moveTopBarFocus(+1); return true
                }
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                    val f = topBar.findFocus()
                    resetKeyControllers()
                    centerKeyController.swallowNextUp(event.keyCode)
                    if (f is TextView) f.performClick() else hideTopBar()
                    return true
                }
            }
            return super.dispatchKeyEvent(event)
        }

        // ---------- 主阅读区快捷键 ----------
        when (event.keyCode) {
            KeyEvent.KEYCODE_MENU -> {
                if (action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                    resetKeyControllers()
                    activity.showThemePanel()
                }
                return true
            }
            KeyEvent.KEYCODE_BACK -> {
                if (action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                    resetKeyControllers()
                    topBarShownAt = SystemClock.uptimeMillis()
                    showTopBar()
                }
                return true
            }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                when (centerKeyController.onKeyEvent(event, longPressEnabled = true)) {
                    is RemoteKeyController.Action.ShortTap -> toggleCatalog(true)
                    is RemoteKeyController.Action.LongPress -> requestNotes()
                    else -> Unit
                }
                return true
            }
        }

        val jumpMode = Theme.longPressJump(activity)

        // ---------- 连续滚动模式 ----------
        if (isScrollLayout()) {
            val down = event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN ||
                event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT
            val up = event.keyCode == KeyEvent.KEYCODE_DPAD_UP ||
                event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT
            if (down || up) {
                val dir = if (down) 1 else -1
                when (dirKeyController.onKeyEvent(event, longPressEnabled = jumpMode)) {
                    is RemoteKeyController.Action.ShortTap -> {
                        if (isPdfPaged() && !Theme.autoScroll(activity)) {
                            handlePdfPageTurn(dir, allowChapterJump = true)
                        } else {
                            val lines = Theme.scrollKeyLines(activity)
                            evalJs("window.scrollLines($dir, $lines)")
                            mainHandler.postDelayed({ if (!released) refreshHud() }, 300)
                        }
                    }
                    is RemoteKeyController.Action.RepeatStep -> {
                        if (isPdfPaged() && !Theme.autoScroll(activity)) {
                            handlePdfPageTurn(dir, allowChapterJump = false)
                        } else {
                            val lines = Theme.scrollKeyLines(activity)
                            evalJs("window.scrollLines($dir, $lines)")
                            mainHandler.postDelayed({ if (!released) refreshHud() }, 300)
                        }
                    }
                    is RemoteKeyController.Action.LongPress -> {
                        stopAutoScroll()
                        jumpChapter(dir)
                    }
                    RemoteKeyController.Action.None -> Unit
                }
                return true
            }
            return super.dispatchKeyEvent(event)
        }

        // ---------- 分页模式方向键 ----------
        val vertical = Theme.verticalPaging(activity)
        val isNext = event.keyCode in (
            if (vertical) intArrayOf(KeyEvent.KEYCODE_DPAD_DOWN)
            else intArrayOf(KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_DOWN)
            )
        val isPrev = event.keyCode in (
            if (vertical) intArrayOf(KeyEvent.KEYCODE_DPAD_UP)
            else intArrayOf(KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_UP)
            )
        if (!isNext && !isPrev) return super.dispatchKeyEvent(event)

        val dir = if (isNext) 1 else -1
        when (dirKeyController.onKeyEvent(event, longPressEnabled = jumpMode)) {
            is RemoteKeyController.Action.ShortTap -> nextPageOrChapter(dir)
            is RemoteKeyController.Action.RepeatStep -> nextPageOnly(dir)
            is RemoteKeyController.Action.LongPress -> jumpChapter(dir)
            RemoteKeyController.Action.None -> Unit
        }
        return true
    }

    init {
        val bg = Theme.bgColor(activity)
        setBackgroundColor(bg)
        isFocusable = true
        isFocusableInTouchMode = true
        val barFg = Theme.fgColor(bg)

        // ---- 顶栏（浮层，不挤压正文）----
        titleText = TextView(activity).apply {
            textSize = 18f
            setTextColor(barFg)
            maxLines = 1
        }
        topBarHint = TextView(activity).apply {
            text = "提示：再按一次返回键直接回书架"
            textSize = 13f
            setTextColor(Theme.secondaryColor(bg))
            setPadding(dip(24), 0, dip(24), dip(6))
            visibility = GONE
        }
        val topBarButtons = listOf(
            barButton("返回书架", barFg) { exitReader() },
            barButton("注释", barFg) { requestNotes() },
            barButton("朗读", barFg) { toggleTts() },
            barButton("滚动", barFg) { toggleAutoScroll() },
            barButton("设置", barFg) { activity.showThemePanel() },
        )
        // 修复索引：0=返回书架, 1=注释, 2=朗读, 3=滚动, 4=设置
        ttsButton = topBarButtons[2]
        val btnRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(TextView(activity).apply {
                text = ""
                layoutParams = LinearLayout.LayoutParams(0, 0, 1f)
            })
            topBarButtons.forEach { addView(it) }
        }
        topBarFocusables = topBarButtons
        topBar = FrameLayout(activity).apply {
            setBackgroundColor(if (Theme.isDark(bg)) 0xF2181818.toInt() else 0xF2F2EDE2.toInt())
            addView(LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                addView(topBarHint)
                addView(LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dip(24), dip(8), dip(24), dip(10))
                    addView(titleText, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                    addView(btnRow)
                })
            })
            visibility = GONE
        }

        // ---- WebView ----
        webView = createWebView()

        loadingText = TextView(activity).apply {
            text = "加载中..."
            textSize = 20f
            setTextColor(Theme.secondaryColor(bg))
            gravity = Gravity.CENTER
            visibility = GONE
        }

        contentWrap = FrameLayout(activity).apply {
            addView(webView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
            addView(loadingText, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        }
        addView(contentWrap, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        // ---- 四角信息（时间 / 章节 / 书名 / 进度）----
        fun hudText(g: Int): TextView = TextView(activity).apply {
            textSize = 13f
            setTextColor(Theme.secondaryColor(bg))
            alpha = 0.72f
            gravity = g
            setPadding(dip(30), dip(16), dip(30), dip(16))
            isFocusable = false
            isClickable = false
        }
        hudTopLeft = hudText(Gravity.START)
        hudTopRight = hudText(Gravity.END)
        hudBottomLeft = hudText(Gravity.START)
        hudBottomRight = hudText(Gravity.END)
        val hudLayer = FrameLayout(activity).apply {
            isClickable = false
            isFocusable = false
            addView(hudTopLeft, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START))
            addView(hudTopRight, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.END))
            addView(hudBottomLeft, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.START))
            addView(hudBottomRight, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.END))
        }
        addView(hudLayer, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        // TTS 状态提示（居中的小胶囊）
        ttsStatus = TextView(activity).apply {
            textSize = 14f
            setTextColor(0xFFFFFFFF.toInt())
            setPadding(dip(22), dip(10), dip(22), dip(10))
            background = GradientDrawable().apply {
                setColor(0xCC000000.toInt())
                cornerRadius = dip(20).toFloat()
            }
            visibility = GONE
            isFocusable = false
            isClickable = false
        }
        addView(ttsStatus, LayoutParams(
            LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER,
        ))

        refreshHudVisibility()
        mainHandler.postDelayed(clockRunnable, 30_000)
        mainHandler.postDelayed(autoSaveRunnable, 20_000)

        // ---- 目录浮层（书名独立置顶，不随章节滚动）----
        val catBg = if (Theme.isDark(bg)) 0xF0141414.toInt() else 0xF0FAF7F0.toInt()
        catalogTitle = TextView(activity).apply {
            text = book.title
            textSize = 20f
            setTextColor(Theme.accentColor(bg))
            setPadding(dip(24), dip(20), dip(24), dip(12))
        }
        catalogList = ListView(activity).apply {
            adapter = catalogAdapter
            setBackgroundColor(Color.TRANSPARENT)
            setPadding(dip(16), 0, dip(16), dip(24))
        }
        catalogList.onItemClickListener =
            AdapterView.OnItemClickListener { _, _, position, _ ->
                toggleCatalog(false)
                loadChapter(position, 0)
            }
        fastJumpBanner = TextView(activity).apply {
            text = "长按 ↑↓ 10 秒：快速跳跃（100 章/次）"
            textSize = 13f
            setTextColor(Theme.secondaryColor(bg))
            setPadding(dip(24), dip(10), dip(24), dip(16))
        }
        catalogOverlay = FrameLayout(activity).apply {
            visibility = GONE
            setBackgroundColor(0x99000000.toInt())
            addView(LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(catBg)
                addView(catalogTitle)
                addView(catalogList, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f,
                ))
                addView(fastJumpBanner)
            }, LayoutParams(dip(620), LayoutParams.MATCH_PARENT, Gravity.START))
            setOnClickListener { toggleCatalog(false) }
        }

        addView(catalogOverlay, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        // ---- 注释浮层（长按 OK 打开）：书单 + 详情两层 ----
        val notesBg = if (Theme.isDark(bg)) 0xF0141414.toInt() else 0xF0FAF7F0.toInt()
        notesList = ListView(activity).apply {
            adapter = notesAdapter
            setBackgroundColor(Color.TRANSPARENT)
            setPadding(dip(16), 0, dip(16), dip(24))
        }
        notesList.onItemClickListener =
            AdapterView.OnItemClickListener { _, _, position, _ ->
                notes.getOrNull(position)?.let { showNoteDetail(it.second) }
            }
        val notesTitle = TextView(activity).apply {
            text = "本章注释"
            textSize = 20f
            setTextColor(Theme.accentColor(bg))
            setPadding(dip(24), dip(20), dip(24), dip(12))
        }
        val notesHint = TextView(activity).apply {
            text = "OK 查看 · 返回键关闭"
            textSize = 13f
            setTextColor(Theme.secondaryColor(bg))
            setPadding(dip(24), dip(4), dip(24), dip(8))
        }
        notesDetailText = TextView(activity).apply {
            textSize = 17f
            setTextColor(Theme.fgColor(bg))
            setLineSpacing(0f, 1.6f)
            setPadding(dip(36), dip(28), dip(36), dip(28))
            gravity = Gravity.START
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }
        val screenW = resources.displayMetrics.widthPixels
        val screenH = resources.displayMetrics.heightPixels
        notesScroll = ScrollView(activity).apply {
            isFocusable = true
            isFocusableInTouchMode = true
            setBackgroundColor(notesBg)
            setPadding(dip(8), dip(8), dip(8), dip(8))
            addView(notesDetailText)
        }
        notesDetail = FrameLayout(activity).apply {
            visibility = GONE
            setBackgroundColor(0xCC000000.toInt())
            addView(notesScroll, LayoutParams(
                (screenW * 0.72f).toInt(), (screenH * 0.62f).toInt(), Gravity.CENTER,
            ))
        }
        notesOverlay = FrameLayout(activity).apply {
            visibility = GONE
            setBackgroundColor(0x99000000.toInt())
            addView(LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(notesBg)
                addView(notesTitle)
                addView(notesHint)
                addView(notesList, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f,
                ))
            }, LayoutParams((screenW * 0.52f).toInt(), LayoutParams.MATCH_PARENT, Gravity.START))
            addView(notesDetail, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        }
        addView(notesOverlay, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        addView(topBar, LayoutParams(LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP))

        loadShellHtml()
    }

    private fun loadShellHtml() {
        val bg = Theme.bgColor(activity)
        val fg = Theme.readerTextColor(activity)
        pageLoaded = false
        webView.loadDataWithBaseURL(
            "https://weread.qq.com/", pageHtml(bg, fg), "text/html", "utf-8", null,
        )
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebView(): WebView = WebView(activity).apply {
        settings.javaScriptEnabled = true
        settings.textZoom = 100
        settings.layoutAlgorithm = WebSettings.LayoutAlgorithm.NORMAL
        settings.useWideViewPort = false
        settings.loadWithOverviewMode = false
        settings.domStorageEnabled = false
        setBackgroundColor(Color.TRANSPARENT)
        isFocusable = true
        isFocusableInTouchMode = true
        addJavascriptInterface(Bridge(), "AndroidBridge")
        webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                if (released || view !== webView) return
                pageLoaded = true
                // 同步一次性注入全部排版和主题配置，避免异步 capturePosition/restorePosition 竞态把用户拉回第 0 页
                val cfg = buildInitConfigJson()
                evalJs("window.initConfig($cfg)") {
                    if (released) return@evalJs
                    pendingContent?.let { (b, s, seq) -> deliver(b, s, seq) }
                }
            }

            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?,
            ): WebResourceResponse? {
                val u = request?.url?.toString() ?: return null
                if (!u.startsWith("https://wc-reader.local/fonts/")) return null
                val name = u.substringAfterLast('/')
                if (!SAFE_FONT_NAME.matches(name)) return null
                return try {
                    val stream = activity.assets.open("fonts/$name")
                    val mime = when {
                        name.endsWith(".woff2") -> "font/woff2"
                        name.endsWith(".woff") -> "font/woff"
                        name.endsWith(".otf") -> "font/otf"
                        else -> "font/ttf"
                    }
                    WebResourceResponse(mime, null, stream).apply {
                        responseHeaders = mapOf("Access-Control-Allow-Origin" to "*")
                    }
                } catch (_: Exception) {
                    null
                }
            }

            override fun onRenderProcessGone(
                view: WebView?,
                detail: RenderProcessGoneDetail?,
            ): Boolean {
                val crashed = if (Build.VERSION.SDK_INT >= 26) detail?.didCrash() == true else true
                android.util.Log.e("ReaderView", "WebView render process gone, crashed=$crashed")
                mainHandler.post { handleWebViewRenderProcessGone(view) }
                return true
            }
        }
        webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(message: ConsoleMessage?): Boolean {
                message?.let { android.util.Log.i("ReaderJS", it.message()) }
                return true
            }
        }
    }

    private fun handleWebViewRenderProcessGone(deadView: WebView?) {
        if (released || deadView !== webView) return
        webViewAttached = false
        try {
            deadView.stopLoading()
            deadView.removeJavascriptInterface("AndroidBridge")
            deadView.webViewClient = WebViewClient()
            deadView.webChromeClient = null
            contentWrap.removeView(deadView)
            deadView.destroy()
        } catch (_: Exception) {
        }
        if (webViewRenderCrashes >= MAX_RENDER_CRASH_RETRIES) {
            showChapterError("渲染进程多次崩溃，请返回书架重试", loadSeq)
            return
        }
        webViewRenderCrashes++
        activity.showToast("页面渲染异常，正在恢复…")
        webView = createWebView()
        webViewAttached = true
        contentWrap.addView(
            webView, 0,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT),
        )
        loadShellHtml()
        currentChapter()?.let {
            loadChapter(currentChapterIdx, lastOffset.coerceAtLeast(0), lastPercent)
        }
    }

    private fun currentFontFamily(): String = when (Theme.readerFont(activity)) {
        "serif" -> "'WC-Serif', serif"
        "sans" -> "'WC-Sans', sans-serif"
        "kai" -> "'WC-Kai', serif"
        "xihei" -> "'WC-XiHei', sans-serif"
        "yozai" -> "'WC-Yozai', serif"
        "glow" -> "'WC-Glow', sans-serif"
        "smiley" -> "'WC-Smiley', sans-serif"
        "mono" -> "monospace"
        else -> ""
    }

    private fun buildInitConfigJson(): String = JSONObject().apply {
        put("fontPx", activity.fontSizeSp.toDouble())
        put("lineHeight", Theme.lineHeight(activity).toDouble())
        put("marginPx", Theme.marginPx(activity))
        put("marginTopPx", Theme.marginTopPx(activity))
        put("marginBottomPx", Theme.marginBottomPx(activity))
        put("instant", Theme.instantPage(activity))
        put("fontFamily", currentFontFamily())
        put("bold", Theme.readerBold(activity))
        put("twoColumn", Theme.twoColumn(activity))
        put("pdfMode", isPdfMode())
        put("scrollMode", isScrollLayout())
        put("bg", Theme.toHex(Theme.bgColor(activity)))
        put("fg", Theme.toHex(Theme.readerTextColor(activity)))
    }.toString()

    /** 胶囊按钮：透明底 + 焦点强调色填充，与书架/设置风格统一 */
    private fun barButton(text: String, fgColor: Int, tag: String? = null, onClick: () -> Unit): TextView =
        TextView(activity).apply {
            this.text = text
            if (tag != null) this.tag = tag
            isFocusable = true
            isFocusableInTouchMode = true
            textSize = 16f
            setTextColor(fgColor)
            setPadding(dip(14), dip(9), dip(14), dip(9))
            background = GradientDrawable().apply {
                cornerRadius = dip(20).toFloat()
                setColor(0x14FFFFFF)
                setStroke(dip(1), 0x33FFFFFF)
            }
            setOnClickListener { onClick() }
            setOnFocusChangeListener { v, hasFocus ->
                v.animate().scaleX(if (hasFocus) 1.03f else 1f)
                    .scaleY(if (hasFocus) 1.03f else 1f).setDuration(110).start()
                v.background = GradientDrawable().apply {
                    cornerRadius = dip(20).toFloat()
                    if (hasFocus) {
                        setColor(0xFF4A90D9.toInt())
                        setStroke(dip(1), 0x66FFFFFF)
                    } else {
                        setColor(0x14FFFFFF)
                        setStroke(dip(1), 0x33FFFFFF)
                    }
                }
                (v as TextView).setTextColor(if (hasFocus) 0xFFFFFFFF.toInt() else fgColor)
            }
        }

    // ---------- 数据 ----------

    fun setChapters(list: List<Chapter>) {
        chapters = list
        catalogAdapter.notifyDataSetChanged()
    }

    fun openAt(chapterUid: Long, chapterOffset: Int, percent: Float = 0f) {
        val idx = chapters.indexOfFirst { it.chapterUid == chapterUid }
        loadChapter(if (idx >= 0) idx else 0, chapterOffset, percent)
    }

    fun nextChapterUid(): Long? =
        chapters.getOrNull(currentChapterIdx + 1)?.chapterUid

    fun showChapterContent(content: ChapterContent, seq: Int) {
        if (released || seq != loadSeq) return
        contentFormat = content.format
        notes = runCatching { extractNotesFromHtml(content.html) }.getOrDefault(emptyList())
        notesAdapter.notifyDataSetChanged()
        val body = extractBody(content.html)
        pendingContent = Triple(body, content.style, seq)
        val pdf = isPdfMode()
        evalJs("window.setPdfMode($pdf); window.setScrollMode(${pdf || Theme.autoScroll(activity)});")
        if (pageLoaded) deliver(body, content.style, seq)
    }

    private fun extractNotesFromHtml(html: String): List<Pair<Int, String>> {
        val out = mutableListOf<Pair<Int, String>>()
        val ftRegex = Regex(
            "<p[^>]*class=\"[^\"]*\\bft\\b[^\"]*\"[^>]*>(.*?)</p>",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
        )
        for (m in ftRegex.findAll(html)) {
            val inner = m.groupValues[1]
            val text = inner
                .replace(Regex("<[^>]+>"), "")
                .replace(Regex("\\[\\d+\\]"), "")
                .trim()
            if (text.isNotEmpty()) out.add(out.size to text)
        }
        val imgRegex = Regex("<img[^>]*qqreader-footnote[^>]*>", RegexOption.IGNORE_CASE)
        for (m in imgRegex.findAll(html)) {
            val alt = Regex("alt=\"([^\"]*)\"").find(m.value)?.groupValues?.get(1) ?: ""
            if (alt.isNotEmpty()) out.add(out.size to alt)
        }
        return out
    }

    private fun extractBody(html: String): String {
        var h = html
        val xmlEnd = h.indexOf("?>")
        if (h.trimStart().startsWith("<?xml") && xmlEnd >= 0) h = h.substring(xmlEnd + 2)
        val lower = h.lowercase()
        val bodyStart = lower.indexOf("<body")
        if (bodyStart < 0) return h
        val contentStart = lower.indexOf(">", bodyStart) + 1
        val bodyEnd = lower.lastIndexOf("</body>")
        if (contentStart <= 0 || bodyEnd <= contentStart) return h
        return h.substring(contentStart, bodyEnd)
    }

    private fun deliver(body: String, style: String, seq: Int) {
        if (released || seq != loadSeq) return
        pendingContent = null
        loadingText.visibility = GONE
        evalJs("window.loadChapterContent(${jsStr(body)}, ${jsStr(style)}, $seq)")
    }

    fun showChapterError(msg: String, seq: Int = loadSeq) {
        if (released || seq != loadSeq) return
        chapterLoading = false
        pageTurnInFlight = false
        loadingText.visibility = VISIBLE
        loadingText.text = "加载失败: $msg"
    }

    fun setLoading(loading: Boolean) {
        loadingText.visibility = if (loading) VISIBLE else GONE
        if (loading) loadingText.text = "加载中..."
    }

    fun loadChapter(
        idx: Int,
        resumeOffset: Int,
        resumePercent: Float = 0f,
        goLastPage: Boolean = false,
        goBottom: Boolean = false,
    ) {
        if (released || idx < 0 || idx >= chapters.size) return
        // 只有真正加载过至少一章后切换章节，才上报/保存上一章进度，避免开书时把进度覆盖成第 0 章
        if (hasLoadedAnyChapter && currentChapterIdx != idx && chapters.isNotEmpty()) {
            saveProgress(captureAsync = false)
        }
        resetKeyControllers()
        currentChapterIdx = idx
        pendingLastPage = goLastPage
        pendingBottom = goBottom
        pendingOffset = if (resumeOffset > 0) resumeOffset else -1
        pendingPercent = resumePercent
        lastOffset = pendingOffset
        lastPercent = pendingPercent
        chapterLoading = true
        pageTurnInFlight = false
        loadSeq++
        setLoading(true)
        titleText.text = "${book.title} · ${chapters[idx].title}"
        activity.loadChapterContent(chapters[idx].chapterUid, loadSeq)
    }

    fun onChapterLoadFinished(seq: Int = loadSeq) {
        if (released || seq != loadSeq) return
        // 真正完成由 Bridge.onRendered 解除 chapterLoading；仅在异常或未送达渲染时兜底
        if (pendingContent == null && loadingText.visibility == VISIBLE && loadingText.text.startsWith("加载失败")) {
            chapterLoading = false
        }
    }

    fun currentChapter(): Chapter? = chapters.getOrNull(currentChapterIdx)

    /** 捕获当前位置（字符偏移 + 章节百分比） */
    private fun capturePosition(onResult: (Int, Float) -> Unit) {
        if (released || !pageLoaded || !hasLoadedAnyChapter) {
            onResult(lastOffset, lastPercent)
            return
        }
        evalJs("window.capturePosition()") { raw ->
            val t = raw?.trim()?.trim('"') ?: ""
            val parts = t.split(",")
            val off = parts.getOrNull(0)?.trim()?.toFloatOrNull()?.toInt() ?: -1
            val pct = parts.getOrNull(1)?.trim()?.toFloatOrNull() ?: 0f
            lastOffset = off
            lastPercent = pct
            onResult(off, pct)
        }
    }

    fun applyZoom() {
        capturePosition { off, pct ->
            evalJs("window.setZoom(${activity.fontSizeSp}, $off, $pct)")
        }
        mainHandler.postDelayed({ if (!released) refreshHud() }, 350)
    }

    /** 应用阅读字体与加粗 */
    fun applyFont() {
        val family = currentFontFamily()
        val bold = Theme.readerBold(activity)
        capturePosition { off, pct ->
            evalJs("window.setFontFamily(${jsStr(family)}, $bold, $off, $pct)")
        }
    }

    fun applyTheme() {
        val bg = Theme.bgColor(activity)
        val fg = Theme.readerTextColor(activity)
        setBackgroundColor(bg)
        topBar.setBackgroundColor(if (Theme.isDark(bg)) 0xF2181818.toInt() else 0xF2F2EDE2.toInt())
        titleText.setTextColor(Theme.fgColor(bg))
        val sec = Theme.secondaryColor(bg)
        hudTopLeft.setTextColor(sec)
        hudTopRight.setTextColor(sec)
        hudBottomLeft.setTextColor(sec)
        hudBottomRight.setTextColor(sec)
        updateHudStyle()
        evalJs("window.setTheme('${Theme.toHex(bg)}', '${Theme.toHex(fg)}')")
        refreshHudVisibility()
    }

    fun applyLayoutPrefs() {
        val topPad = Theme.marginTopPx(activity)
        val botPad = Theme.marginBottomPx(activity)
        updateHudStyle()
        val hInset = Theme.marginPx(activity)
        hudTopLeft.setPadding(hInset, dip(2), hInset, dip(2))
        hudTopRight.setPadding(hInset, dip(2), hInset, dip(2))
        hudBottomLeft.setPadding(hInset, dip(2), hInset, dip(2))
        hudBottomRight.setPadding(hInset, dip(2), hInset, dip(2))
        capturePosition { off, pct ->
            evalJs(
                "window.setLayoutPrefs(${Theme.lineHeight(activity)}, ${Theme.marginPx(activity)}, $topPad, $botPad, ${Theme.instantPage(activity)}, $off, $pct)",
            )
        }
    }

    /** 四角信息：悬浮透明显示，不使用任何底色 */
    private fun updateHudStyle() {
        hudTopLeft.background = null
        hudTopRight.background = null
        hudBottomLeft.background = null
        hudBottomRight.background = null
    }

    // ---------- 自动滚动 ----------

    private fun isPdfMode(): Boolean = contentFormat == "pdf"

    private fun isPdfPaged(): Boolean =
        isPdfMode() && Theme.pdfPaged(activity)

    private fun isScrollLayout(): Boolean =
        Theme.autoScroll(activity) || isPdfMode()

    /** 双栏排版切换（会保持当前阅读位置） */
    fun applyColumns() {
        capturePosition { off, pct ->
            evalJs("window.setTwoColumn(${Theme.twoColumn(activity)}, $off, $pct)")
        }
    }

    fun applyReaderMode(announce: Boolean = true) {
        resetKeyControllers()
        val on = isScrollLayout()
        updateHudStyle()
        capturePosition { off0, pct0 ->
            val off = if (off0 >= 0) off0 else lastOffset
            val pct = if (pct0 > 0f) pct0 else lastPercent
            evalJs("window.setPdfMode(${isPdfMode()}); window.setScrollMode($on);")
            mainHandler.postDelayed({
                if (released) return@postDelayed
                evalJs("window.restorePosition($off, $pct)") {
                    if (Theme.autoScroll(activity) && !ttsReading) startAutoScroll()
                    refreshHud()
                }
            }, 450)
        }
        if (on && announce) {
            activity.showToast(
                if (Theme.autoScroll(activity)) "已进入连续滚动，方向键可前后滚动"
                else "PDF 模式：连续滚动，方向键可前后滚动",
            )
        }
    }

    private fun startAutoScroll() {
        if (released || !Theme.autoScroll(activity)) return
        val level = Theme.scrollSpeed(activity)
        val adaptive = Theme.scrollAdaptive(activity)
        val basePx = 5f + level * 8f
        val cps = 4f + level * 2.5f
        evalJs("window.startAutoScroll($basePx, $cps, $adaptive)")
    }

    private fun stopAutoScroll() {
        evalJs("window.stopAutoScroll()")
    }

    fun applyAutoScrollSpeed() {
        if (!Theme.autoScroll(activity)) return
        evalJs("window.__autoRaf ? 1 : 0") { running ->
            if (running?.contains("1") == true) startAutoScroll()
        }
    }

    private fun toggleAutoScroll() {
        if (!Theme.autoScroll(activity)) {
            Theme.setAutoScroll(activity, true)
            applyReaderMode()
            return
        }
        Theme.setAutoScroll(activity, false)
        stopAutoScroll()
        applyReaderMode()
        activity.showToast("已关闭滚动阅读")
    }

    fun pauseAutoScrollForPanel() {
        resetKeyControllers()
        if (Theme.autoScroll(activity)) stopAutoScroll()
    }

    // ---------- Edge TTS 朗读（免费在线） ----------

    private var ttsPlayer: EdgeTtsPlayer? = null
    private var ttsReading = false
    private var ttsPendingNext = false

    private fun toggleTts() {
        if (ttsReading) {
            stopTts()
        } else {
            startTtsInternal()
        }
    }

    private fun startTtsInternal() {
        if (released || ttsReading) return
        saveProgress(captureAsync = false)
        stopAutoScroll()
        capturePosition { off, _ ->
            if (released) return@capturePosition
            val o = (if (off >= 0) off else lastOffset).coerceAtLeast(0)
            evalJs("window.textFromOffset($o)") { raw ->
                val text = runCatching {
                    JSONTokener(raw ?: "").nextValue() as String
                }.getOrNull() ?: ""
                if (text.isBlank()) {
                    activity.showToast("本章没有可朗读的文字")
                    return@evalJs
                }
                ttsReading = true
                ttsPendingNext = false
                ttsAudioStarted = false
                updateTtsButton()
                showTtsStatus("正在连接语音服务…")
                mainHandler.removeCallbacks(ttsWatchdog)
                mainHandler.postDelayed(ttsWatchdog, 45_000)
                ttsPlayer?.stop()
                evalJs("window.setTtsCursorFromRawOffset($o); window.clearTtsHighlight && window.clearTtsHighlight()")
                ttsPlayer = EdgeTtsPlayer(activity, Theme.edgeVoice(activity))
                ttsPlayer?.speak(
                    text,
                    onStatus = { s ->
                        mainHandler.post {
                            if (released || !ttsReading) return@post
                            showTtsStatus(s)
                            if (s == "开始播放") {
                                ttsAudioStarted = true
                                mainHandler.removeCallbacks(ttsWatchdog)
                                mainHandler.postDelayed({ if (!released) hideTtsStatus() }, 1500)
                            }
                        }
                    },
                    onDone = { mainHandler.post { if (!released) onTtsChapterDone() } },
                    onSentence = { sentence ->
                        if (!released && ttsReading) {
                            val q = JSONObject.quote(sentence)
                            evalJs("window.highlightTts($q)")
                        }
                    },
                    onError = { msg ->
                        mainHandler.post {
                            if (released) return@post
                            ttsReading = false
                            ttsAudioStarted = false
                            mainHandler.removeCallbacks(ttsWatchdog)
                            hideTtsStatus()
                            updateTtsButton()
                            activity.showToast(msg)
                        }
                    },
                )
            }
        }
    }

    private fun onTtsChapterDone() {
        if (!ttsReading) return
        hideTtsStatus()
        val next = currentChapterIdx + 1
        if (next in chapters.indices) {
            ttsPendingNext = true
            ttsReading = false
            updateTtsButton()
            loadChapter(next, 0, 0f)
        } else {
            stopTts()
            activity.showToast("全书朗读完成")
        }
    }

    private fun stopTts() {
        ttsReading = false
        ttsPendingNext = false
        ttsAudioStarted = false
        mainHandler.removeCallbacks(ttsWatchdog)
        hideTtsStatus()
        ttsPlayer?.stop()
        evalJs("window.clearTtsHighlight && window.clearTtsHighlight()")
        updateTtsButton()
        if (!released) activity.showToast("已停止朗读")
    }

    fun onTtsVoiceChanged() {
        if (ttsReading) stopTts()
    }

    private fun showTtsStatus(text: String) {
        if (!::ttsStatus.isInitialized) return
        ttsStatus.text = text
        ttsStatus.visibility = VISIBLE
    }

    private fun hideTtsStatus() {
        if (::ttsStatus.isInitialized) ttsStatus.visibility = GONE
    }

    private fun updateTtsButton() {
        ttsButton?.text = if (ttsReading) "停止朗读" else "朗读"
    }

    // ---------- 四角信息 ----------

    private fun clockText(): String = java.text.SimpleDateFormat(
        "HH:mm", java.util.Locale.getDefault(),
    ).format(java.util.Date())

    fun refreshHudVisibility() {
        refreshHud()
    }

    private fun refreshHud() {
        if (released || !pageLoaded) return
        if (isPdfPaged() && !Theme.autoScroll(activity)) {
            evalJs("window.scrollPageInfo(0.9)") { info ->
                val raw = info?.trim()?.trim('"') ?: return@evalJs
                val parts = raw.split(",")
                if (parts.size == 2) {
                    val page = parts[0].trim().toIntOrNull() ?: 1
                    val total = parts[1].trim().toIntOrNull() ?: 1
                    updateHud((page - 1).coerceAtLeast(0), total)
                }
            }
            return
        }
        if (isScrollLayout()) {
            evalJs("window.scrollPercent()") { info ->
                val pct = info?.trim()?.trim('"')?.toFloatOrNull() ?: 0f
                updateHud(0, 100, pct)
            }
            return
        }
        evalJs("window.pageInfo()") { info ->
            val raw = info?.trim()?.trim('"') ?: return@evalJs
            val parts = raw.split(",")
            if (parts.size == 2) {
                val page = parts[0].trim().toIntOrNull() ?: 0
                val total = parts[1].trim().toIntOrNull() ?: 1
                updateHud(page, total)
            }
        }
    }

    private fun updateHud(page: Int, total: Int, scrollPct: Float = -1f) {
        setCorner(hudTopLeft, 0, page, total, scrollPct)
        setCorner(hudTopRight, 1, page, total, scrollPct)
        setCorner(hudBottomLeft, 2, page, total, scrollPct)
        setCorner(hudBottomRight, 3, page, total, scrollPct)
    }

    private fun setCorner(v: TextView, corner: Int, page: Int, total: Int, scrollPct: Float) {
        val chTotal = chapters.size.coerceAtLeast(1)
        val pages = total.coerceAtLeast(1)
        val chapterPct = if (scrollPct >= 0f) {
            scrollPct.toInt().coerceIn(0, 100)
        } else {
            ((page + 1) * 100 / pages).coerceIn(0, 100)
        }
        val frac = if (scrollPct >= 0f) scrollPct / 100f else (page + 1f) / pages
        val overall = ((currentChapterIdx + frac) / chTotal * 100f)
            .toInt().coerceIn(0, 100)
        val text = when (Theme.cornerMode(activity, corner)) {
            Theme.CORNER_TIME -> clockText()
            Theme.CORNER_CHAPTER -> "第 ${currentChapterIdx + 1} / $chTotal 章"
            Theme.CORNER_CHAPTER_NAME -> currentChapter()?.title ?: ""
            Theme.CORNER_PAGES ->
                if (scrollPct >= 0f) "本章 $chapterPct%" else "第 ${page + 1} / $pages 页"
            Theme.CORNER_CHAPTER_PERCENT -> "本章 $chapterPct%"
            Theme.CORNER_BOOK_PERCENT -> "全书 $overall%"
            Theme.CORNER_BOOK -> book.title
            else -> ""
        }
        v.text = text
        v.visibility = if (text.isEmpty()) GONE else VISIBLE
    }

    // ---------- 目录快速跳跃 ----------

    private fun handleCatalogDirection(down: Boolean) {
        val now = SystemClock.uptimeMillis()
        val step = if (down) 1 else -1
        if (catalogHoldAt == 0L) catalogHoldAt = now
        if (!catalogFastMode && now - catalogHoldAt >= Theme.fastJumpSec(activity) * 1000L) {
            enterCatalogFastMode()
        }
        if (catalogFastMode) {
            if (now - catalogFastLastAt < 150) return
            catalogFastLastAt = now
            moveCatalogSelection(step * Theme.fastJumpChapters(activity))
        } else {
            if (now - catalogFastLastAt < 60) return
            catalogFastLastAt = now
            moveCatalogSelection(step)
        }
    }

    private fun moveCatalogSelection(delta: Int) {
        if (chapters.isEmpty()) return
        val cur = catalogList.selectedItemPosition.takeIf { it >= 0 } ?: currentChapterIdx
        val next = (cur + delta).coerceIn(0, chapters.size - 1)
        catalogList.setSelection(next)
        catalogList.requestFocus()
    }

    private fun enterCatalogFastMode() {
        catalogFastMode = true
        fastJumpBanner.text =
            "快速跳跃：每次 ${Theme.fastJumpChapters(activity)} 章 · 返回键退出"
        fastJumpBanner.setTextColor(Theme.accentColor(Theme.bgColor(activity)))
        activity.showToast(
            "快速跳跃模式：每次 ${Theme.fastJumpChapters(activity)} 章，返回键退出",
        )
    }

    private fun exitCatalogFastMode() {
        catalogFastMode = false
        resetFastBanner()
        activity.showToast("已退出快速跳跃")
    }

    private fun resetFastBanner() {
        fastJumpBanner.text =
            "长按 ↑↓ ${Theme.fastJumpSec(activity)} 秒：快速跳跃（${Theme.fastJumpChapters(activity)} 章/次）"
        fastJumpBanner.setTextColor(Theme.secondaryColor(Theme.bgColor(activity)))
    }

    // ---------- 遥控器翻页与跳章 ----------

    private fun canTurnPageNow(): Boolean {
        if (released || !pageLoaded || chapterLoading) return false
        if (pageTurnInFlight) {
            if (SystemClock.uptimeMillis() - lastPageTurnAt > 800L) {
                pageTurnInFlight = false
            } else {
                return false
            }
        }
        return true
    }

    private fun jumpChapter(dir: Int, toast: Boolean = true) {
        if (released || chapters.isEmpty()) return
        val target = currentChapterIdx + dir
        if (target in chapters.indices) {
            loadChapter(target, 0)
            if (toast) {
                val t = chapters.getOrNull(target)?.title ?: ""
                val prefix = if (dir > 0) "已跳到下一章" else "已跳到上一章"
                activity.showToast(if (t.isNotEmpty()) "$prefix：$t" else prefix)
            }
        } else if (toast) {
            activity.showToast(if (dir > 0) "已经是最后一章" else "已经是第一章")
        }
    }

    /** PDF 手动翻页：按屏滚动；allowChapterJump=true 且到边界时按 autoNextChapter 决定是否跨章 */
    private fun handlePdfPageTurn(dir: Int, allowChapterJump: Boolean) {
        if (!canTurnPageNow()) return
        pageTurnInFlight = true
        lastPageTurnAt = SystemClock.uptimeMillis()
        val probe = if (dir > 0) "window.atScrollBottom()" else "window.atScrollTop()"
        evalJs(probe) { r ->
            mainHandler.post {
                pageTurnInFlight = false
                if (released || chapterLoading) return@post
                if (r?.contains("true") == true) {
                    if (!allowChapterJump || !Theme.autoNextChapter(activity)) {
                        activity.showToast(if (dir > 0) "已是本章最后一页" else "已是本章第一页")
                        return@post
                    }
                    val target = currentChapterIdx + dir
                    if (target in chapters.indices) {
                        loadChapter(target, 0, 0f, goBottom = dir < 0)
                    } else {
                        activity.showToast(if (dir > 0) "已经是最后一章" else "已经是第一章")
                    }
                } else {
                    val stepDir = if (dir > 0) 1 else -1
                    evalJs("window.scrollPageSmooth($stepDir, 0.9)")
                    mainHandler.postDelayed({ if (!released) refreshHud() }, 450)
                }
            }
        }
    }

    /** 翻页；章内边界继续按则按 autoNextChapter 决定是否跨章 */
    private fun nextPageOrChapter(dir: Int) {
        if (!canTurnPageNow()) return
        pageTurnInFlight = true
        lastPageTurnAt = SystemClock.uptimeMillis()
        val probe = if (dir > 0) "window.tryNext()" else "window.tryPrev()"
        evalJs(probe) { moved ->
            mainHandler.post {
                pageTurnInFlight = false
                if (released || chapterLoading) return@post
                val isTrue = moved?.contains("true") == true
                if (!isTrue) {
                    if (!Theme.autoNextChapter(activity)) {
                        activity.showToast(if (dir > 0) "已是本章最后一页" else "已是本章第一页")
                        return@post
                    }
                    val target = currentChapterIdx + dir
                    if (target in chapters.indices) {
                        loadChapter(target, 0, 0f, goLastPage = dir < 0)
                    } else {
                        activity.showToast(if (dir > 0) "已经是最后一章" else "已经是第一章")
                    }
                } else {
                    checkChapterEnd()
                }
            }
        }
    }

    /** 快进翻页：仅在当前章内翻页，绝不跨章 */
    private fun nextPageOnly(dir: Int) {
        if (!canTurnPageNow()) return
        pageTurnInFlight = true
        lastPageTurnAt = SystemClock.uptimeMillis()
        val probe = if (dir > 0) "window.tryNext()" else "window.tryPrev()"
        evalJs(probe) { moved ->
            mainHandler.post {
                pageTurnInFlight = false
                if (released || chapterLoading) return@post
                if (moved?.contains("true") == true) {
                    checkChapterEnd()
                } else {
                    activity.showToast(if (dir > 0) "已是本章最后一页" else "已是本章第一页")
                }
            }
        }
    }

    private fun checkChapterEnd() {
        evalJs("window.pageInfo()") { info ->
            val raw = info?.trim()?.trim('"') ?: return@evalJs
            val parts = raw.split(",")
            if (parts.size == 2) {
                val page = parts[0].trim().toIntOrNull() ?: 0
                val total = parts[1].trim().toIntOrNull() ?: 1
                updateHud(page, total)
                saveLocalPosition()
                if (total > 0 && page >= total - 1) saveProgress(captureAsync = true)
            }
        }
    }

    private fun saveLocalPosition(force: Boolean = false) {
        val chapter = currentChapter() ?: return
        val now = System.currentTimeMillis()
        if (!force && now - lastLocalSaveAt < 900) return
        lastLocalSaveAt = now
        val chUid = chapter.chapterUid
        capturePosition { off, pct ->
            LocalProgress.save(activity, book.bookId, chUid, off, pct)
        }
    }

    private fun showTopBar() {
        resetKeyControllers()
        stopAutoScroll()
        topBarHint.text = if (Theme.backKeyExits(activity)) {
            "提示：再按一次返回键直接回书架"
        } else {
            "提示：返回键回到阅读 · 选择「返回书架」退出"
        }
        topBar.visibility = VISIBLE
        topBarHint.visibility = VISIBLE
        topBar.findFocus()?.clearFocus()
        topBar.post { if (!released && topBar.visibility == VISIBLE) topBarFocusables.firstOrNull()?.requestFocus() }
    }

    private fun hideTopBar(resumeAutoScroll: Boolean = true) {
        resetKeyControllers()
        topBarHint.visibility = GONE
        topBar.visibility = GONE
        webView.requestFocus()
        if (resumeAutoScroll && Theme.autoScroll(activity) && !ttsReading) {
            mainHandler.postDelayed({ if (!released && topBar.visibility != VISIBLE && catalogOverlay.visibility != VISIBLE && notesOverlay.visibility != VISIBLE) startAutoScroll() }, 250)
        }
    }

    private fun exitReader() {
        resetKeyControllers()
        if (ttsReading) {
            ttsReading = false
            ttsAudioStarted = false
            mainHandler.removeCallbacks(ttsWatchdog)
            hideTtsStatus()
            ttsPlayer?.stop()
            updateTtsButton()
        }
        saveProgress(captureAsync = false)
        onBackToShelf()
    }

    fun saveProgress(captureAsync: Boolean = true) {
        if (!hasLoadedAnyChapter) return
        val chapter = currentChapter() ?: return
        val chUid = chapter.chapterUid
        val off = lastOffset
        val pct = lastPercent
        LocalProgress.save(activity, book.bookId, chUid, off, pct)
        activity.reportProgress(chUid, 0, 0, contentFormat)
        if (captureAsync && !released && pageLoaded) {
            capturePosition { o2, p2 ->
                LocalProgress.save(activity, book.bookId, chUid, o2, p2)
            }
        }
    }

    // ---------- 目录 ----------

    private fun toggleCatalog(show: Boolean) {
        resetKeyControllers()
        if (show) stopAutoScroll() else exitCatalogFastModeSilently()
        catalogOverlay.visibility = if (show) VISIBLE else GONE
        if (show) {
            resetFastBanner()
            catalogList.post {
                if (!released && catalogOverlay.visibility == VISIBLE) {
                    catalogList.setSelection(currentChapterIdx)
                    catalogList.requestFocus()
                }
            }
        } else {
            webView.requestFocus()
            if (Theme.autoScroll(activity) && !ttsReading) {
                mainHandler.postDelayed({ if (!released) startAutoScroll() }, 250)
            }
        }
    }

    private fun exitCatalogFastModeSilently() {
        catalogFastMode = false
        catalogHoldAt = 0L
        resetFastBanner()
    }

    inner class CatalogAdapter : BaseAdapter() {
        override fun getCount(): Int = chapters.size
        override fun getItem(position: Int): Chapter = chapters[position]
        override fun getItemId(position: Int): Long = chapters[position].chapterUid

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val tv = (convertView as? TextView) ?: TextView(context).apply {
                textSize = 16f
                setPadding(dip(20), dip(14), dip(20), dip(14))
            }
            val chapter = chapters[position]
            tv.text = "　".repeat((chapter.level - 1).coerceAtLeast(0)) + chapter.title
            val bg = Theme.bgColor(activity)
            tv.setTextColor(if (position == currentChapterIdx) Theme.accentColor(bg) else Theme.fgColor(bg))
            return tv
        }
    }

    // ---------- 注释 ----------

    private fun requestNotes() {
        if (notes.isEmpty()) {
            activity.showToast("本章没有注释")
            return
        }
        resetKeyControllers()
        hideTopBar(resumeAutoScroll = false)
        stopAutoScroll()
        notesDetail.visibility = GONE
        notesOverlay.visibility = VISIBLE
        notesList.post {
            if (!released && notesOverlay.visibility == VISIBLE) {
                notesList.setSelection(0)
                notesList.requestFocus()
            }
        }
    }

    private fun showNoteDetail(text: String) {
        notesDetailText.text = text
        notesDetail.visibility = VISIBLE
        notesScroll.post { notesScroll.scrollTo(0, 0) }
        notesScroll.requestFocus()
    }

    private fun notesScrollStep(): Int =
        (notesScroll.height * 0.8f).toInt().coerceAtLeast(dip(120))

    private fun dismissNotes() {
        if (notesDetail.visibility == VISIBLE) {
            notesDetail.visibility = GONE
            notesList.requestFocus()
        } else {
            notesOverlay.visibility = GONE
            webView.requestFocus()
            if (Theme.autoScroll(activity) && !ttsReading) {
                mainHandler.postDelayed({ if (!released) startAutoScroll() }, 250)
            }
        }
    }

    inner class NotesAdapter : BaseAdapter() {
        override fun getCount(): Int = notes.size
        override fun getItem(position: Int): Pair<Int, String> = notes[position]
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val tv = (convertView as? TextView) ?: TextView(context).apply {
                textSize = 15f
                setPadding(dip(20), dip(14), dip(20), dip(14))
            }
            val (id, text) = notes[position]
            tv.text = "${id + 1}. ${text.take(40)}${if (text.length > 40) "…" else ""}"
            tv.setTextColor(Theme.fgColor(Theme.bgColor(activity)))
            return tv
        }
    }

    // ---------- JS 桥 ----------

    inner class Bridge {
        @JavascriptInterface
        fun onRendered(totalPages: Int, seq: Int) {
            mainHandler.post {
                if (released || seq != loadSeq) return@post
                chapterLoading = false
                hasLoadedAnyChapter = true
                pageTurnInFlight = false
                loadingText.visibility = GONE
                if (ttsPendingNext) {
                    ttsPendingNext = false
                    mainHandler.postDelayed({ if (!released) startTtsInternal() }, 300)
                    refreshHud()
                    return@post
                }
                when {
                    isScrollLayout() -> {
                        if (pendingBottom) {
                            pendingBottom = false
                            pendingLastPage = false
                            pendingOffset = -1
                            pendingPercent = 0f
                            evalJs("window.scrollTo(0, document.body.scrollHeight)") {
                                lastOffset = -1
                                lastPercent = 100f
                                if (Theme.autoScroll(activity)) {
                                    mainHandler.postDelayed({ if (!released) startAutoScroll() }, 250)
                                }
                                refreshHud()
                            }
                        } else {
                            val off = pendingOffset
                            val pct = pendingPercent
                            pendingLastPage = false
                            pendingOffset = -1
                            pendingPercent = 0f
                            evalJs("window.restorePosition($off, $pct)") {
                                if (off < 0 && pct <= 0f) {
                                    lastOffset = -1
                                    lastPercent = 0f
                                }
                                if (Theme.autoScroll(activity)) {
                                    mainHandler.postDelayed({ if (!released) startAutoScroll() }, 250)
                                }
                                refreshHud()
                            }
                        }
                    }
                    pendingLastPage -> {
                        pendingLastPage = false
                        pendingBottom = false
                        pendingOffset = -1
                        pendingPercent = 0f
                        evalJs("window.gotoLast()") {
                            refreshHud()
                            capturePosition { _, _ -> }
                        }
                    }
                    pendingOffset >= 0 || pendingPercent > 0f -> {
                        val off = pendingOffset
                        val pct = pendingPercent
                        pendingBottom = false
                        pendingOffset = -1
                        pendingPercent = 0f
                        evalJs("window.restorePosition($off, $pct)") {
                            lastOffset = off
                            lastPercent = pct
                            refreshHud()
                        }
                    }
                    else -> {
                        pendingBottom = false
                        refreshHud()
                    }
                }
            }
        }

        @JavascriptInterface
        fun onLayoutChanged(totalPages: Int, seq: Int) {
            mainHandler.post {
                if (released || seq != loadSeq) return@post
                refreshHud()
            }
        }

        @JavascriptInterface
        fun onScrollChapterEnd() {
            mainHandler.post {
                if (released || chapterLoading || !Theme.autoScroll(activity)) return@post
                val target = currentChapterIdx + 1
                if (target in chapters.indices) {
                    loadChapter(target, 0, 0f)
                } else {
                    activity.showToast("已经是最后一章")
                }
            }
        }
    }

    // ---------- 工具 ----------

    private fun jsStr(s: String): String {
        val sb = StringBuilder(s.length + 16)
        sb.append('"')
        for (ch in s) {
            when (ch) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                '<' -> sb.append("\\u003c")
                '>' -> sb.append("\\u003e")
                '&' -> sb.append("\\u0026")
                else -> if (ch.code < 0x20) sb.append("\\u%04x".format(ch.code)) else sb.append(ch)
            }
        }
        sb.append('"')
        return sb.toString()
    }

    private fun dip(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    // ---------- 资源释放 ----------

    private var released = false

    fun release() {
        if (released) return
        released = true
        webViewAttached = false
        resetKeyControllers()
        mainHandler.removeCallbacksAndMessages(null)
        try {
            ttsPlayer?.stop()
            ttsPlayer = null
        } catch (_: Exception) {
        }
        try {
            webView.stopLoading()
            webView.removeJavascriptInterface("AndroidBridge")
            webView.webViewClient = WebViewClient()
            webView.webChromeClient = null
            (webView.parent as? ViewGroup)?.removeView(webView)
            webView.destroy()
        } catch (_: Exception) {
        }
    }
}
