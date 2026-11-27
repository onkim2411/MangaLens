// 만화 번역 오버레이 — 백그라운드 (이미지 가져오기, AI 호출, 캐시)

const DEFAULTS = {
  provider: 'gemini',              // 'gemini' | 'claude'
  geminiKey: '',
  geminiModel: 'gemini-flash-latest',
  claudeKey: '',
  claudeModel: 'claude-sonnet-5-5',
  targetLang: '한국어',
  includeSfx: false,
  memo: '',
  minSize: 250,
  concurrency: 2,
  displayMode: 'below',            // 'below'(이미지 밑 줄글) | 'overlay'(말풍선 덮기)
  autoSites: '',                   // 자동 번역할 사이트 주소, 줄마다 하나
};

async function getSettings() {
  return await chrome.storage.local.get(DEFAULTS);
}

/* ---------------- 캐시 ---------------- */

function hash(str) {
  let h = 5381;
  for (let i = 0; i < str.length; i++) h = ((h << 5) + h + str.charCodeAt(i)) | 0;
  return (h >>> 0).toString(36);
}
function cacheKey(src, s) {
  const model = s.provider === 'claude' ? s.claudeModel : s.geminiModel;
  return 'c:' + hash([src, s.provider, model, s.targetLang, s.includeSfx, s.memo].join('|'));
}
async function cacheGet(src, s) {
  const k = cacheKey(src, s);
  const r = await chrome.storage.local.get(k);
  return r[k] || null;
}
async function cachePut(src, s, items) {
  await chrome.storage.local.set({ [cacheKey(src, s)]: items });
}
async function cacheClear() {
  const all = await chrome.storage.local.get(null);
  const keys = Object.keys(all).filter(k => k.startsWith('c:'));
  if (keys.length) await chrome.storage.local.remove(keys);
  return keys.length;
}

/* ---------------- 이미지 처리 ---------------- */

const MAX_SIDE = 1568;

async function blobToBase64(blob) {
  const buf = new Uint8Array(await blob.arrayBuffer());
  let bin = '';
  const CH = 0x8000;
  for (let i = 0; i < buf.length; i += CH) bin += String.fromCharCode.apply(null, buf.subarray(i, i + CH));
  return btoa(bin);
}

// 비트맵(필요하면 잘라낸 영역)을 AI에 보낼 조각들로 나눔. 세로로 긴 웹툰형 이미지는 여러 조각으로.
async function makeTiles(bmp, crop) {
  const sx = crop ? crop.x : 0, sy = crop ? crop.y : 0;
  const W = crop ? crop.w : bmp.width, H = crop ? crop.h : bmp.height;
  const starts = [];
  let segH = H;
  if (H / W > 2.2) {
    segH = Math.round(W * 1.6);
    const step = Math.round(segH * 0.85);
    for (let y = 0; ; y += step) {
      if (y + segH >= H) { starts.push(Math.max(0, H - segH)); break; }
      starts.push(y);
    }
  } else {
    starts.push(0);
  }
  const tiles = [];
  for (const y of [...new Set(starts)]) {
    const h = Math.min(segH, H - y);
    const scale = Math.min(1, MAX_SIDE / Math.max(W, h));
    const cw = Math.max(1, Math.round(W * scale)), ch = Math.max(1, Math.round(h * scale));
    const canvas = new OffscreenCanvas(cw, ch);
    const ctx = canvas.getContext('2d');
    ctx.fillStyle = '#fff';
    ctx.fillRect(0, 0, cw, ch);
    ctx.drawImage(bmp, sx, sy + y, W, h, 0, 0, cw, ch);
    const blob = await canvas.convertToBlob({ type: 'image/jpeg', quality: 0.9 });
    tiles.push({ y, h, data: await blobToBase64(blob) });
  }
  return { tiles, H };
}

/* ---------------- AI 호출 ---------------- */

function buildPrompt(s) {
  const lang = s.targetLang || '한국어';
  return `You are an expert manga/comic translator.
Find every piece of foreign-language text in this image (speech bubbles, thought bubbles, narration boxes, captions, signs, handwritten notes) and translate it into ${lang}.
${s.includeSfx
    ? `Also include sound effects / onomatopoeia drawn in the art, translated as natural ${lang} onomatopoeia.`
    : 'Skip sound effects / onomatopoeia drawn as part of the art.'}
${s.memo ? `Reader's notes about this work (character names, tone, terms) — follow them:\n${s.memo}\n` : ''}
Rules:
- One entry per bubble or text block. Merge all lines of the same bubble into one entry.
- "box_2d" is [ymin, xmin, ymax, xmax] as integers normalized to 0-1000 relative to THIS image. It must cover the area where the text sits (for bubbles, the inside of the bubble).
- Translate naturally, not word-for-word. Keep each character's speech style consistent (for Korean: keep 반말/존댓말 and personality).
- Skip text that is already in ${lang}, and skip page numbers, watermarks and site logos.
- List entries in reading order (Japanese manga: right-to-left, top-to-bottom).
Output ONLY a JSON array, no markdown, no commentary:
[{"box_2d":[ymin,xmin,ymax,xmax],"text":"original text","tr":"translation"}]
If there is no text, output [].`;
}

function parseItems(text) {
  if (!text) return [];
  let t = text.replace(/```(?:json)?/gi, '').trim();
  const a = t.indexOf('['), b = t.lastIndexOf(']');
  if (a === -1 || b === -1) return [];
  let arr;
  try { arr = JSON.parse(t.slice(a, b + 1)); } catch { return []; }
  if (!Array.isArray(arr)) return [];
  return arr
    .filter(o => o && Array.isArray(o.box_2d) && o.box_2d.length === 4 && (o.tr || o.translation))
    .map(o => {
      let [y0, x0, y1, x1] = o.box_2d.map(Number);
      if ([y0, x0, y1, x1].some(n => !isFinite(n))) return null;
      if (y1 < y0) [y0, y1] = [y1, y0];
      if (x1 < x0) [x0, x1] = [x1, x0];
      const c = n => Math.max(0, Math.min(1000, n));
      return { box: [c(y0), c(x0), c(y1), c(x1)], text: String(o.text || ''), tr: String(o.tr || o.translation) };
    })
    .filter(Boolean);
}

// 내 키로 쓸 수 있는 모델 중 가장 새로운 일반 Flash 모델 고르기
async function pickGeminiModel(key, failed) {
  const res = await fetch(`https://generativelanguage.googleapis.com/v1beta/models?pageSize=1000&key=${encodeURIComponent(key)}`);
  if (!res.ok) return null;
  const data = await res.json().catch(() => ({}));
  const ver = n => {
    const m = n.match(/gemini-(\d+)(?:\.(\d+))?/);
    if (!m) return -1;
    return (+m[1]) * 1000 + (+(m[2] || 0)) + (/-\d{3}$/.test(n) ? 0 : 0.5);
  };
  let best = null, bestV = -2;
  for (const mo of data.models || []) {
    const name = String(mo.name || '').replace('models/', '');
    const n = name.toLowerCase();
    if (!(mo.supportedGenerationMethods || []).includes('generateContent')) continue;
    if (!n.startsWith('gemini') || !n.includes('flash')) continue;
    if (/(lite|tts|image|live|audio|embedding|robotics|exp|preview|thinking)/.test(n)) continue;
    if (name === failed) continue;
    const v = ver(n);
    if (v > bestV) { best = name; bestV = v; }
  }
  return best;
}

async function callGemini(b64, s, retried = false) {
  try {
    return await callGeminiOnce(b64, s);
  } catch (e) {
    if (retried || !/model/i.test(e.message)) throw e;
    const picked = await pickGeminiModel(s.geminiKey, s.geminiModel);
    if (!picked) throw e;
    await chrome.storage.local.set({ geminiModel: picked });
    return await callGemini(b64, { ...s, geminiModel: picked }, true);
  }
}

async function callGeminiOnce(b64, s) {
  if (!s.geminiKey) throw new Error('Gemini API 키가 설정되지 않았어요. 설정에서 입력해 주세요.');
  const url = `https://generativelanguage.googleapis.com/v1beta/models/${encodeURIComponent(s.geminiModel)}:generateContent?key=${encodeURIComponent(s.geminiKey)}`;
  const res = await fetch(url, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({
      contents: [{ role: 'user', parts: [
        { inline_data: { mime_type: 'image/jpeg', data: b64 } },
        { text: buildPrompt(s) },
      ] }],
      generationConfig: { responseMimeType: 'application/json' },
    }),
  });
  const data = await res.json().catch(() => ({}));
  if (!res.ok) throw new Error(`Gemini 오류 (${res.status}): ${data?.error?.message || res.statusText}`);
  const parts = data?.candidates?.[0]?.content?.parts || [];
  return parseItems(parts.map(p => p.text || '').join(''));
}

async function callClaude(b64, s) {
  if (!s.claudeKey) throw new Error('Claude API 키가 설정되지 않았어요. 설정에서 입력해 주세요.');
  const res = await fetch('https://api.anthropic.com/v1/messages', {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
      'x-api-key': s.claudeKey,
      'anthropic-version': '2023-06-01',
      'anthropic-dangerous-direct-browser-access': 'true',
    },
    body: JSON.stringify({
      model: s.claudeModel,
      max_tokens: 4096,
      messages: [{ role: 'user', content: [
        { type: 'image', source: { type: 'base64', media_type: 'image/jpeg', data: b64 } },
        { type: 'text', text: buildPrompt(s) },
      ] }],
    }),
  });
  const data = await res.json().catch(() => ({}));
  if (!res.ok) throw new Error(`Claude 오류 (${res.status}): ${data?.error?.message || res.statusText}`);
  return parseItems((data.content || []).filter(c => c.type === 'text').map(c => c.text).join(''));
}

function overlapRatio(a, b) {
  const y0 = Math.max(a[0], b[0]), x0 = Math.max(a[1], b[1]);
  const y1 = Math.min(a[2], b[2]), x1 = Math.min(a[3], b[3]);
  const inter = Math.max(0, y1 - y0) * Math.max(0, x1 - x0);
  const area = r => Math.max(1, (r[2] - r[0]) * (r[3] - r[1]));
  return inter / Math.min(area(a), area(b));
}
function dedupe(items) {
  const out = [];
  for (const it of items) {
    const i = out.findIndex(o => overlapRatio(o.box, it.box) > 0.6);
    if (i === -1) out.push(it);
    else {
      const area = r => (r[2] - r[0]) * (r[3] - r[1]);
      if (area(it.box) > area(out[i].box)) out[i] = it; // 잘린 쪽보다 온전한 쪽을 남김
    }
  }
  return out;
}

async function translateBitmap(bmp, crop, s) {
  const { tiles, H } = await makeTiles(bmp, crop);
  const call = s.provider === 'claude' ? callClaude : callGemini;
  let all = [];
  for (const t of tiles) {
    const items = await call(t.data, s);
    for (const it of items) {
      const [y0, x0, y1, x1] = it.box;
      all.push({
        ...it,
        box: [
          ((t.y + (y0 / 1000) * t.h) / H) * 1000, x0,
          ((t.y + (y1 / 1000) * t.h) / H) * 1000, x1,
        ],
      });
    }
  }
  return tiles.length > 1 ? dedupe(all) : all;
}

/* ---------------- 메시지 처리 ---------------- */

async function handleTranslateUrl(src) {
  const s = await getSettings();
  const cached = await cacheGet(src, s);
  if (cached) return { items: cached, cached: true };
  let blob;
  try {
    const res = await fetch(src, { credentials: 'include' });
    if (!res.ok) throw new Error('HTTP ' + res.status);
    blob = await res.blob();
    if (blob.type && !blob.type.startsWith('image/')) throw new Error('not image');
  } catch {
    return { needCapture: true };
  }
  let bmp;
  try { bmp = await createImageBitmap(blob); } catch { return { needCapture: true }; }
  const items = await translateBitmap(bmp, null, s);
  await cachePut(src, s, items);
  return { items };
}

async function handleTranslateData(key, dataUrl) {
  const s = await getSettings();
  const cached = await cacheGet(key, s);
  if (cached) return { items: cached, cached: true };
  const blob = await (await fetch(dataUrl)).blob();
  const bmp = await createImageBitmap(blob);
  const items = await translateBitmap(bmp, null, s);
  await cachePut(key, s, items);
  return { items };
}

let lastCapture = 0;
async function handleCapture(windowId, clip, dpr) {
  const s = await getSettings();
  const wait = 600 - (Date.now() - lastCapture); // 크롬 캡처 횟수 제한 대응
  if (wait > 0) await new Promise(r => setTimeout(r, wait));
  lastCapture = Date.now();
  const dataUrl = await chrome.tabs.captureVisibleTab(windowId, { format: 'png' });
  const bmp = await createImageBitmap(await (await fetch(dataUrl)).blob());
  const crop = {
    x: Math.max(0, Math.round(clip.x * dpr)),
    y: Math.max(0, Math.round(clip.y * dpr)),
    w: Math.round(clip.w * dpr),
    h: Math.round(clip.h * dpr),
  };
  crop.w = Math.min(crop.w, bmp.width - crop.x);
  crop.h = Math.min(crop.h, bmp.height - crop.y);
  if (crop.w < 10 || crop.h < 10) return { items: [] };
  return { items: await translateBitmap(bmp, crop, s) };
}

chrome.runtime.onMessage.addListener((msg, sender, sendResponse) => {
  (async () => {
    try {
      switch (msg.type) {
        case 'getSettings': return await getSettings();
        case 'translateUrl': return await handleTranslateUrl(msg.src);
        case 'translateData': return await handleTranslateData(msg.key, msg.dataUrl);
        case 'translateCapture': return await handleCapture(sender.tab.windowId, msg.clip, msg.dpr);
        case 'cachePut': { const s = await getSettings(); await cachePut(msg.src, s, msg.items); return { ok: true }; }
        case 'cacheClear': return { removed: await cacheClear() };
        case 'popup': return await sendToTab(msg.tabId, { action: msg.action }, 0);
        case 'openOptions': chrome.runtime.openOptionsPage(); return { ok: true };
        case 'toggleSite': {
          const s = await getSettings();
          const list = s.autoSites.split(/\s+/).filter(Boolean);
          const i = list.indexOf(msg.host);
          if (i === -1) list.push(msg.host); else list.splice(i, 1);
          await chrome.storage.local.set({ autoSites: list.join('\n') });
          return { on: i === -1 };
        }
        default: return { error: 'unknown message' };
      }
    } catch (e) {
      return { error: e?.message || String(e) };
    }
  })().then(sendResponse);
  return true;
});

/* ---------------- 탭에 콘텐츠 스크립트 넣기 ---------------- */

async function ensureInjected(tabId, frameId = 0) {
  try {
    const r = await chrome.tabs.sendMessage(tabId, { action: 'ping' }, { frameId });
    if (r && r.ok) return;
  } catch { /* 아직 없음 */ }
  const target = { tabId, frameIds: [frameId] };
  await chrome.scripting.insertCSS({ target, files: ['content.css'] });
  await chrome.scripting.executeScript({ target, files: ['content.js'] });
}

async function sendToTab(tabId, message, frameId = 0) {
  try {
    await ensureInjected(tabId, frameId);
    return await chrome.tabs.sendMessage(tabId, message, { frameId });
  } catch (e) {
    return { error: '이 페이지에서는 실행할 수 없어요 (크롬 설정 페이지, 웹스토어 등은 막혀 있어요).' };
  }
}

chrome.runtime.onInstalled.addListener(() => {
  chrome.contextMenus.create({ id: 'mto-one', title: '이 이미지 번역하기', contexts: ['image'] });
  chrome.contextMenus.create({ id: 'mto-auto', title: '이 페이지 자동 번역 켜기/끄기', contexts: ['page', 'image'] });
});

chrome.contextMenus.onClicked.addListener((info, tab) => {
  if (!tab?.id) return;
  if (info.menuItemId === 'mto-one') sendToTab(tab.id, { action: 'translateOne', src: info.srcUrl }, info.frameId || 0);
  if (info.menuItemId === 'mto-auto') sendToTab(tab.id, { action: 'toggleAuto' }, info.frameId || 0);
});

chrome.commands.onCommand.addListener(async (command, tab) => {
  tab = tab || (await chrome.tabs.query({ active: true, currentWindow: true }))[0];
  if (!tab?.id) return;
  if (command === 'toggle-auto') sendToTab(tab.id, { action: 'toggleAuto' });
  if (command === 'toggle-visible') sendToTab(tab.id, { action: 'toggleVisible' });
});
