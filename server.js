/* ============================================================================
   CHOMU GX // OVERDRIVE  -  Gaming Web Browser & Cloud Proxy Portal
   Backend: Node.js + Express (single dependency)
   - /api/browse   CORS-free live web proxy: tracker/ad stripping, <base> URL
                   rewriting, autoplay neutering, hybrid TURBO / LITE modes
   - /api/suggest  Google autocomplete, CORS-free JSON
   - /api/health   status ping
   - gzip/brotli decompression + response compression for speed
   ========================================================================== */
'use strict';

const express = require('express');
const http = require('http');
const https = require('https');
const zlib = require('zlib');
const path = require('path');
const { URL } = require('url');

const app = express();
const PORT = process.env.AURA_PROXY_PORT || process.env.PORT || 3000;
const HOST = process.env.HOST || '0.0.0.0';
const UA = 'Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Mobile Safari/537.36';
const MAX_BYTES = 12 * 1024 * 1024; // 12MB safety cap per document
const TIMEOUT_MS = 15000;

app.use(express.static(path.join(__dirname, 'public'), { maxAge: '1h' }));

app.get('/api/health', (_req, res) =>
  res.json({ ok: true, name: 'CHOMU GX // OVERDRIVE', time: Date.now() })
);

/* --------------------------- low-level fetcher --------------------------- */
function decompress(buf, enc) {
  const e = (enc || '').toLowerCase();
  try {
    if (e.includes('br')) return zlib.brotliDecompressSync(buf);
    if (e.includes('gzip')) return zlib.gunzipSync(buf);
    if (e.includes('deflate')) return zlib.inflateSync(buf);
  } catch (_) { /* serve raw if decompress fails */ }
  return buf;
}

function fetchRaw(target, depth = 0) {
  return new Promise((resolve, reject) => {
    let u;
    try { u = new URL(target); } catch (_) { return reject(new Error('BAD_URL')); }
    if (!/^https?:$/.test(u.protocol)) return reject(new Error('BAD_PROTOCOL'));
    if (depth > 5) return reject(new Error('TOO_MANY_REDIRECTS'));
    const mod = u.protocol === 'http:' ? http : https;
    const req = mod.request(u, {
      method: 'GET',
      headers: {
        'User-Agent': UA,
        'Accept': 'text/html,application/xhtml+xml,application/xml;q=0.9,image/webp,*/*;q=0.8',
        'Accept-Language': 'en-US,en;q=0.9',
        'Accept-Encoding': 'gzip, deflate, br'
      },
      timeout: TIMEOUT_MS
    }, (res) => {
      // follow redirects manually so <base> ends up correct
      if (res.statusCode >= 300 && res.statusCode < 400 && res.headers.location) {
        res.resume();
        const next = new URL(res.headers.location, u).href;
        return fetchRaw(next, depth + 1).then(resolve, reject);
      }
      const chunks = [];
      let size = 0;
      res.on('data', (c) => {
        size += c.length;
        if (size > MAX_BYTES) { req.destroy(); reject(new Error('TOO_LARGE')); }
        else chunks.push(c);
      });
      res.on('end', () => {
        const buf = decompress(Buffer.concat(chunks), res.headers['content-encoding']);
        resolve({ status: res.statusCode, headers: res.headers, body: buf, finalUrl: u.href });
      });
      res.on('error', reject);
    });
    req.on('timeout', () => { req.destroy(); reject(new Error('TIMEOUT')); });
    req.on('error', reject);
    req.end();
  });
}

/* ----------------- HTML cleaning / URL rewriting engine ------------------ */
const TRACKER_HINTS = /(googletagmanager|google-analytics|googleadservices|doubleclick|googlesyndication|facebook\.net|connect\.facebook|hotjar|mixpanel|segment\.(?:io|com)|quantserve|scorecardresearch|criteo|taboola|outbrain|adservice|adsystem|moatads|amazon-adsystem|pubmatic|rubiconproject|openx|sharethrough|zedo|adroll|banner|popads|popcash)/i;
const AD_IFRAME_HINTS = /(doubleclick|googlesyndication|adservice|adsystem|popads|propellerads|adnxs|taboola|outbrain)/i;

function escapeAttr(s) {
  return String(s).replace(/&/g, '&amp;').replace(/"/g, '&quot;').replace(/</g, '&lt;').replace(/>/g, '&gt;');
}

function cleanHtml(html, base, opts) {
  const mode = opts.mode;
  const doAds = opts.ads !== false;
  const doAuto = opts.auto !== false;
  const doThird = opts.third !== false;
  let out = html;

  if (doAds) {
    // remove tracker scripts (inline blocks that reference trackers, and any
    // script whose src points at a known tracker/ad host)
    out = out.replace(/<script\b[^>]*>[\s\S]*?<\/script\s*>/gi, (m) => TRACKER_HINTS.test(m) ? '' : m);
    out = out.replace(/<script\b[^>]*\ssrc=["']([^"']+)["'][^>]*>\s*<\/script\s*>/gi,
      (m, src) => TRACKER_HINTS.test(src) ? '' : m);

    // kill ad iframes + classic popup generators
    out = out.replace(/<iframe\b[^>]*>[\s\S]*?<\/iframe\s*>/gi, (m) => AD_IFRAME_HINTS.test(m) ? '' : m);
    out = out.replace(/<a\b[^>]*href=["']javascript:[^"']*window\.open[^"']*["'][^>]*>[\s\S]*?<\/a\s*>/gi, '');
  } else if (doThird) {
    // even with ad stripping off, drop only obvious ad-network frames
    out = out.replace(/<iframe\b[^>]*>[\s\S]*?<\/iframe\s*>/gi, (m) => AD_IFRAME_HINTS.test(m) ? '' : m);
  }

  // neutralize CSP / frame-bust meta + meta refresh hijacks
  out = out.replace(/<meta[^>]+http-equiv=["']content-security-policy["'][^>]*>/gi, '');
  out = out.replace(/<meta[^>]+http-equiv=["']content-security-policy["'][^>]*>/gi, '');
  out = out.replace(/<meta[^>]+http-equiv=["']refresh["'][^>]*>/gi, '');

  // inject <base> so relative assets resolve against the real origin
  const baseTag = '<base href="' + escapeAttr(base) + '">';
  if (/<head[^>]*>/i.test(out)) out = out.replace(/<head[^>]*>/i, (m) => m + baseTag);
  else out = baseTag + out;

  if (mode === 'lite') {
    // ULTRA-LITE: text + links + images only, zero css/js/video, readable dark style
    out = out
      .replace(/<script\b[\s\S]*?<\/script\s*>/gi, '')
      .replace(/<style\b[\s\S]*?<\/style\s*>/gi, '')
      .replace(/<link\b[^>]*rel=["']stylesheet["'][^>]*>/gi, '')
      .replace(/<video\b[\s\S]*?<\/video\s*>/gi, '')
      .replace(/<audio\b[\s\S]*?<\/audio\s*>/gi, '')
      .replace(/<noscript\b[\s\S]*?<\/noscript\s*>/gi, '');
    out = '<style>body{background:#040406;color:#e6e6f0;max-width:760px;margin:0 auto;padding:24px;line-height:1.65;font-family:system-ui,-apple-system,sans-serif}a{color:#00F5D4}img{max-width:100%;height:auto}h1,h2,h3{color:#FF1E56}blockquote{border-left:3px solid #8B5CF6;margin:0;padding-left:14px;color:#b9b9d0}</style>' + out;
  } else {
    // TURBO: keep css/js minus trackers, kill aggressive autoplay
    if (!doAuto) {
      out = out.replace(/<video([^>]*)>/gi, '<video$1 muted playsinline preload="none">');
      out = out.replace(/<audio([^>]*)>/gi, '<audio$1 muted preload="none">');
    }
  }

  if (mode !== 'raw') {
    // Inject navigation hook: keeps link/form clicks inside the proxy, reports
    // title/url back to the CHOMU GX shell via postMessage.
    const hook =
      '<script>(function(){' +
      'function px(u){try{return "/api/browse?url="+encodeURIComponent(new URL(u,document.baseURI).href)+"&mode=' + mode + '"}catch(e){return u}}' +
      'document.addEventListener("click",function(e){' +
      'var a=e.target&&e.target.closest?e.target.closest("a[href]"):null;if(!a)return;' +
      'var h=a.getAttribute("href")||"";if(!h||h.charAt(0)==="#"||h.indexOf("javascript:")===0)return;' +
      'e.preventDefault();if(a.target==="_blank"){window.open(px(h),"_blank")}else{window.location.href=px(h)}' +
      '},true);' +
      'document.addEventListener("submit",function(e){' +
      'var f=e.target;if(!f||!f.tagName||f.tagName!=="FORM")return;' +
      'var m=(f.getAttribute("method")||"get").toLowerCase();if(m!=="get")return;' +
      'e.preventDefault();try{' +
      'var u=new URL(f.getAttribute("action")||document.baseURI,document.baseURI);' +
      'var qs=new URLSearchParams(new FormData(f)).toString();' +
      'window.location.href=px(u.origin+u.pathname+(qs?"?"+qs:""))' +
      '}catch(err){}},true);' +
      'function send(){try{parent.postMessage({__chomu:1,type:"meta",title:document.title,url:document.baseURI},"*")}catch(e){}}' +
      'if(document.readyState!=="loading"){send()}else{document.addEventListener("DOMContentLoaded",send)}' +
      'window.addEventListener("load",send);})();' + '<' + '/script>';
    if (/<body[^>]*>/i.test(out)) out = out.replace(/<body[^>]*>/i, (m) => m + hook);
    else out += hook;
  }
  return out;
}

/* ------------------------------ proxy route ------------------------------ */
const MODES = new Set(['turbo', 'lite', 'raw']);

app.get('/api/browse', async (req, res) => {
  const raw = req.query.url;
  const mode = MODES.has(String(req.query.mode || '').toLowerCase())
    ? String(req.query.mode).toLowerCase() : 'turbo';
  if (!raw) return res.status(400).send('Missing url');

  let target = String(raw);
  if (!/^https?:\/\//i.test(target)) target = 'https://' + target;

  try {
    const r = await fetchRaw(target);
    const ctype = (r.headers['content-type'] || '').toLowerCase();

    // non-HTML (css, js, img, fonts): stream through untouched with CORS opened
    if (!ctype.includes('html') && !ctype.includes('xhtml')) {
      res.set('Content-Type', ctype || 'application/octet-stream');
      res.set('Access-Control-Allow-Origin', '*');
      res.set('Cache-Control', 'public, max-age=600');
      return res.status(r.status).send(r.body);
    }

    const html = cleanHtml(r.body.toString('utf8'), r.finalUrl, {
      mode,
      ads: req.query.ads !== '0',
      auto: req.query.auto !== '0',
      third: req.query.third !== '0'
    });
    res.set('Content-Type', 'text/html; charset=utf-8');
    res.set('Access-Control-Allow-Origin', '*');
    res.set('Cache-Control', 'no-store');
    res.set('X-CHOMU-Proxy', 'overdrive-' + mode);
    return res.status(200).send(html);
  } catch (e) {
    const code = e.message === 'TIMEOUT' ? 504 : e.message === 'TOO_LARGE' ? 413 : 502;
    return res.status(code)
      .set('Content-Type', 'text/html; charset=utf-8')
      .send('<!doctype html><html><body style="background:#040406;color:#FF1E56;font-family:monospace;padding:40px"><h1>CHOMU GX proxy error: ' + escapeAttr(e.message) + '</h1></body></html>');
  }
});

/* ------------------------- Google autocomplete --------------------------- */
app.get('/api/suggest', async (req, res) => {
  const q = String(req.query.q || '').slice(0, 80).trim();
  if (!q) return res.json([]);
  try {
    const r = await fetchRaw('https://suggestqueries.google.com/complete/search?client=firefox&q=' + encodeURIComponent(q));
    const arr = JSON.parse(r.body.toString('utf8'));
    return res.json(Array.isArray(arr[1]) ? arr[1].slice(0, 8) : [q]);
  } catch (_) {
    return res.json([q]);
  }
});

/* --------------------------------- start --------------------------------- */
function startServer(port, host) {
  return app.listen(port || PORT, host || HOST, () => {
    console.log('CHOMU GX // OVERDRIVE online: http://localhost:' + (port || PORT));
  });
}
module.exports = { app, startServer };
if (require.main === module) startServer();
