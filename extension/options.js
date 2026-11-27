const DEFAULTS = {
  provider: 'gemini',
  geminiKey: '',
  geminiModel: 'gemini-flash-latest',
  claudeKey: '',
  claudeModel: 'claude-sonnet-5-5',
  targetLang: '한국어',
  includeSfx: false,
  memo: '',
  minSize: 250,
  concurrency: 2,
  displayMode: 'below',
  autoSites: '',
};
const $ = id => document.getElementById(id);

function toggleBoxes() {
  const p = $('provider').value;
  $('gemini-box').classList.toggle('hidden', p !== 'gemini');
  $('claude-box').classList.toggle('hidden', p !== 'claude');
}

(async () => {
  const s = await chrome.storage.local.get(DEFAULTS);
  for (const k of Object.keys(DEFAULTS)) {
    const el = $(k);
    if (!el) continue;
    if (el.type === 'checkbox') el.checked = !!s[k];
    else el.value = s[k];
  }
  toggleBoxes();
})();

$('provider').onchange = toggleBoxes;

$('save').onclick = async () => {
  const out = {};
  for (const k of Object.keys(DEFAULTS)) {
    const el = $(k);
    if (!el) continue;
    if (el.type === 'checkbox') out[k] = el.checked;
    else if (el.type === 'number') out[k] = Number(el.value) || DEFAULTS[k];
    else out[k] = el.value.trim() || (k.endsWith('Key') || k === 'memo' || k === 'autoSites' ? '' : DEFAULTS[k]);
  }
  await chrome.storage.local.set(out);
  $('msg').textContent = '저장했어요 ✓';
  setTimeout(() => ($('msg').textContent = ''), 2000);
};

$('clearCache').onclick = async () => {
  const r = await chrome.runtime.sendMessage({ type: 'cacheClear' });
  $('cacheMsg').textContent = `${r.removed || 0}개 지웠어요`;
};
