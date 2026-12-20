window.createSoundMapper = function createSoundMapper(ctx) {
  const {
    state,
    $,
    escapeHtml,
    optionHtml,
    pairKey,
    status,
    showError,
    renderPreview,
    nextUnresolvedKey,
    stagedFor,
    unstageKey,
    clearStagedEntries,
    syncStagedPreview,
    syncSelectedDiffEntry
  } = ctx;

  const sound = {
    meta: null,
    metaPair: '',
    fromAsset: '',
    toAsset: '',
    allowEmpty: false,
    hintCache: null,
    shortlists: new Map(),
    lastPlayedClip: new Map(),
    targetByHash: new Map(),
    subtitleCounts: new Map(),
    subtitlesInFlight: new Set(),
    activePlayback: null,
    playbackToken: 0,
    audioContext: null,
    audioBuffers: new Map()
  };

  function mapping() {
    return state.simpleMappings.sounds || { source: [], target: [], entries: [] };
  }

  function allEntries() {
    return mapping().entries || [];
  }

  function allTargets() {
    const targets = mapping().target || [];
    if (targets.length > 0) return targets;
    return sound.meta && sound.meta.targetEvents
      ? Object.keys(sound.meta.targetEvents).sort((a, b) => a.localeCompare(b))
      : [];
  }

  function parseKey(key) {
    const parts = key.split('.');
    if (parts.length >= 3) {
      return {
        category: parts[0],
        family: parts.slice(0, -1).join('.'),
        base: parts.slice(1, -1).join('.'),
        action: parts[parts.length - 1]
      };
    }
    if (parts.length === 2) {
      return { category: parts[0], family: parts[0], base: parts[1], action: parts[1] };
    }
    return { category: '', family: key, base: key, action: '' };
  }

  function eventMeta(side, key) {
    if (!sound.meta || !key) return null;
    const events = side === 'source' ? sound.meta.sourceEvents : sound.meta.targetEvents;
    return (events && events[key]) || null;
  }

  function savedValue(sourceKey) {
    const entry = allEntries().find(item => item.key === sourceKey);
    return entry ? entry.value : '';
  }

  function missingCount() {
    return allEntries().filter(entry => !entry.value).length;
  }

  function formatWrappableId(text) {
    return escapeHtml(text).replace(/([._])/g, '$1<wbr>');
  }

  function buildSoundIndex() {
    sound.targetByHash.clear();
    sound.subtitleCounts.clear();
    const targetEvents = (sound.meta && sound.meta.targetEvents) || {};
    for (const [eventId, meta] of Object.entries(targetEvents)) {
      if (meta.subtitle) {
        const subKey = meta.subtitleKey || meta.subtitle.toLowerCase();
        sound.subtitleCounts.set(subKey, (sound.subtitleCounts.get(subKey) || 0) + 1);
      }
      for (const clip of meta.clips || []) {
        if (!clip.hash) continue;
        let set = sound.targetByHash.get(clip.hash);
        if (!set) {
          set = new Set();
          sound.targetByHash.set(clip.hash, set);
        }
        set.add(eventId);
      }
    }
  }

  function sharedTargetsFor(sourceKey) {
    const meta = eventMeta('source', sourceKey);
    const matches = new Set();
    for (const clip of (meta && meta.clips) || []) {
      const targets = clip.hash ? sound.targetByHash.get(clip.hash) : null;
      if (!targets) continue;
      for (const target of targets) matches.add(target);
    }
    return matches;
  }

  function ensureAudioContext() {
    if (!sound.audioContext) {
      const AudioCtx = window.AudioContext || window.webkitAudioContext;
      if (AudioCtx) sound.audioContext = new AudioCtx();
    }
    if (sound.audioContext && sound.audioContext.state === 'suspended') {
      sound.audioContext.resume();
    }
    return sound.audioContext;
  }

  function clearPlayingIndicators() {
    document.querySelectorAll('.is-playing').forEach(el => el.classList.remove('is-playing'));
    document.querySelectorAll('.is-playing-row').forEach(el => el.classList.remove('is-playing-row'));
  }

  function stopPlayback() {
    sound.playbackToken++;
    if (sound.activePlayback) {
      try {
        sound.activePlayback.stop();
      } catch (ignored) {
        // Source may have already finished
      }
      sound.activePlayback = null;
    }
    clearPlayingIndicators();
  }

  function applyPlayAnimation(button, durationMs) {
    button.style.setProperty('--play-duration', Math.max(180, durationMs) + 'ms');
    button.classList.remove('is-playing');
    void button.offsetWidth;
    button.classList.add('is-playing');
  }

  function startPlayIndicator(triggerButton, durationMs, token, clipIndex) {
    if (token !== sound.playbackToken || !triggerButton) return;
    clearPlayingIndicators();
    applyPlayAnimation(triggerButton, durationMs);
    const row = triggerButton.closest('.box, .entry');
    if (!row) return;
    row.classList.add('is-playing-row');
    if (clipIndex < 0) return;
    const accordion = row.querySelector('details.disclosure');
    if (accordion && accordion.open) {
      const clipButton = accordion.querySelector('[data-clip-idx="' + clipIndex + '"]');
      if (clipButton && clipButton !== triggerButton) {
        applyPlayAnimation(clipButton, durationMs);
      }
    }
  }

  function pickWeightedClip(side, key, rawClips, clipIndex) {
    const clips = rawClips || [];
    if (clipIndex >= 0 && clipIndex < clips.length && clips[clipIndex] && clips[clipIndex].hash) {
      return { clip: clips[clipIndex], idx: clipIndex };
    }
    const playable = clips.map((clip, idx) => ({ clip, idx })).filter(item => item.clip && item.clip.hash);
    if (playable.length === 0) return null;

    let pool = playable;
    if (playable.length > 1) {
      const lastHash = sound.lastPlayedClip.get(side + ':' + key);
      const filtered = playable.filter(item => item.clip.hash !== lastHash);
      if (filtered.length > 0) pool = filtered;
    }

    const totalWeight = pool.reduce((sum, item) => sum + Math.max(1, item.clip.weight || 1), 0);
    let roll = Math.random() * totalWeight;
    let picked = pool[0];
    for (const item of pool) {
      roll -= Math.max(1, item.clip.weight || 1);
      if (roll <= 0) {
        picked = item;
        break;
      }
    }
    sound.lastPlayedClip.set(side + ':' + key, picked.clip.hash);
    return picked;
  }

  async function play(side, key, clipIndex = -1, triggerButton = null) {
    const picked = pickWeightedClip(side, key, (eventMeta(side, key) || {}).clips, clipIndex);
    if (!picked) {
      status.className = 'status error';
      status.textContent = 'No cached audio found for ' + (key || side + ' sound');
      return;
    }

    stopPlayback();
    const token = sound.playbackToken;
    const clip = picked.clip;
    const audioCtx = ensureAudioContext();
    if (!audioCtx) throw new Error('Web Audio API is unavailable in this browser');

    let buffer = sound.audioBuffers.get(clip.hash);
    if (!buffer) {
      const response = await fetch('/api/sounds/audio?hash=' + encodeURIComponent(clip.hash));
      if (!response.ok) throw new Error('Audio asset unavailable (' + response.status + ')');
      buffer = await audioCtx.decodeAudioData(await response.arrayBuffer());
      sound.audioBuffers.set(clip.hash, buffer);
    }
    if (token !== sound.playbackToken) return;

    const pitch = clip.pitch || 1.0;
    const source = audioCtx.createBufferSource();
    source.buffer = buffer;
    source.playbackRate.value = pitch;
    const gain = audioCtx.createGain();
    gain.gain.value = Math.min(1.0, Math.max(0.0, clip.volume ?? 1.0));
    source.connect(gain);
    gain.connect(audioCtx.destination);
    sound.activePlayback = source;
    source.onended = () => {
      if (token === sound.playbackToken) {
        sound.activePlayback = null;
        clearPlayingIndicators();
      }
    };
    const durationMs = Math.round(((buffer.duration || 0.4) / pitch) * 1000);
    startPlayIndicator(triggerButton, durationMs, token, picked.idx);
    source.start();
  }

  function wordTokens(text) {
    return text.toLowerCase().split(/[._\s]+/).filter(Boolean);
  }

  function computeDiffHints() {
    if (sound.hintCache) return sound.hintCache;
    const hints = new Map();
    const addHint = (srcFamily, tgtFamily, reason) => {
      if (!srcFamily || !tgtFamily || srcFamily === tgtFamily) return;
      let map = hints.get(srcFamily);
      if (!map) {
        map = new Map();
        hints.set(srcFamily, map);
      }
      if (!map.has(tgtFamily)) map.set(tgtFamily, reason);
    };

    for (const entry of state.diffEntries) {
      if (!entry.value) continue;
      const targetName = entry.value.replace('minecraft:', '').split('[', 1)[0];
      if (targetName) addHint('block.' + entry.block, 'block.' + targetName, 'Matches block');
    }
    for (const entry of (state.simpleMappings.entities || {}).entries || []) {
      if (entry.value) addHint('entity.' + entry.key, 'entity.' + entry.value, 'Matches entity');
    }
    for (const entry of (state.simpleMappings.items || {}).entries || []) {
      if (!entry.value) continue;
      addHint('item.' + entry.key, 'item.' + entry.value, 'Matches item');
      addHint('block.' + entry.key, 'block.' + entry.value, 'Matches item');
      addHint('entity.' + entry.key, 'entity.' + entry.value, 'Matches item');
    }

    const effective = new Map();
    for (const entry of allEntries()) {
      if (entry.value) effective.set(entry.key, entry.value);
    }
    for (const [key, value] of stagedFor('sounds').entries()) {
      if (value) effective.set(key, value);
      else effective.delete(key);
    }

    const mappedByFamily = new Map();
    for (const [sourceKey, targetValue] of effective.entries()) {
      const srcFamily = parseKey(sourceKey).family;
      const tgtFamily = parseKey(targetValue).family;
      addHint(srcFamily, tgtFamily, 'Mapped sibling');
      let set = mappedByFamily.get(srcFamily);
      if (!set) {
        set = new Set();
        mappedByFamily.set(srcFamily, set);
      }
      set.add(tgtFamily);
    }

    for (const [srcFamily, midMap] of [...hints.entries()]) {
      for (const [midFamily, reason] of [...midMap.entries()]) {
        const resolved = mappedByFamily.get(midFamily);
        if (!resolved) continue;
        for (const tgtFamily of resolved) addHint(srcFamily, tgtFamily, reason);
      }
    }

    sound.hintCache = hints;
    return hints;
  }

  function analyzeSubtitle(sourceKey, targetKey) {
    const srcSub = (eventMeta('source', sourceKey) || {}).subtitle || '';
    const tgtMeta = eventMeta('target', targetKey);
    const tgtSub = (tgtMeta && tgtMeta.subtitle) || '';
    if (!tgtSub) return { status: 'none', label: 'No subtitle', score: 8, tone: 'tone-accent' };

    const tgtLower = tgtSub.toLowerCase();
    if (srcSub && tgtLower === srcSub.toLowerCase()) {
      return { status: 'exact', label: 'Matches subtitle: ' + tgtSub, score: 25, tone: 'tone-ok' };
    }
    const subKey = tgtMeta.subtitleKey || tgtLower;
    const count = sound.subtitleCounts.get(subKey) || 0;
    if ((tgtMeta.subtitleKey && tgtMeta.subtitleKey.includes('.generic.')) || count >= 5) {
      return { status: 'generic', label: 'Generic: ' + tgtSub, score: 15, tone: 'tone-ok' };
    }
    if (srcSub) {
      const srcWords = new Set(wordTokens(srcSub).filter(word => word.length >= 4));
      if (wordTokens(tgtLower).some(word => srcWords.has(word))) {
        return { status: 'related', label: 'Similar subtitle: ' + tgtSub, score: 10, tone: 'tone-accent' };
      }
    }
    return { status: 'warn', label: 'Subtitle: ' + tgtSub, score: -8, tone: 'tone-danger' };
  }

  function rankCandidates(sourceKey, ignoreFilters = false) {
    const targets = allTargets();
    if (!sourceKey || targets.length === 0) return [];

    const src = parseKey(sourceKey);
    const sharedSet = sharedTargetsFor(sourceKey);
    const hintsMap = computeDiffHints().get(src.family) || new Map();
    const query = ignoreFilters ? '' : $('soundCandidateSearch').value.trim().toLowerCase();
    const sameActionOnly = !ignoreFilters && $('soundSameAction').checked && src.action !== '';
    const subtitleFilter = ignoreFilters ? 'all' : $('soundSubtitleFilter').value;
    const srcTokens = new Set(wordTokens(src.base));
    const ranked = [];

    for (const target of targets) {
      const tgt = parseKey(target);
      if (sameActionOnly && tgt.action !== src.action) continue;

      const subtitleInfo = analyzeSubtitle(sourceKey, target);
      if (subtitleFilter === 'safe' && subtitleInfo.status === 'warn') continue;
      if (subtitleFilter === 'none' && subtitleInfo.status !== 'none') continue;

      if (query) {
        const tgtSub = ((eventMeta('target', target) || {}).subtitle || '').toLowerCase();
        if (!target.toLowerCase().includes(query) && !tgtSub.includes(query)) continue;
      }

      let score = subtitleInfo.score;
      const reasons = [];
      if (sharedSet.has(target)) {
        score += 100;
        reasons.push('Exact audio');
      }
      if (hintsMap.has(tgt.family)) {
        score += 70;
        reasons.push(hintsMap.get(tgt.family));
      }
      if (src.action && tgt.action === src.action) {
        score += 40;
        if (!sameActionOnly) reasons.push('Same action');
      }
      if (src.category && src.category === tgt.category) score += 8;
      for (const token of wordTokens(tgt.base)) {
        if (srcTokens.has(token)) score += 10;
      }
      ranked.push({ target, score, subtitleInfo, reasons });
    }

    ranked.sort((a, b) => b.score - a.score || a.target.localeCompare(b.target));
    return ranked;
  }

  function ensureShortlist(sourceKey) {
    if (!sourceKey) return [];
    if (!sound.shortlists.has(sourceKey)) {
      const seeded = [];
      const saved = savedValue(sourceKey);
      if (saved) seeded.push(saved);
      for (const item of rankCandidates(sourceKey, true)) {
        if (!seeded.includes(item.target)) seeded.push(item.target);
        if (seeded.length >= (saved ? 3 : 2)) break;
      }
      sound.shortlists.set(sourceKey, seeded);
    }
    return sound.shortlists.get(sourceKey);
  }

  function addToShortlist(sourceKey, targetKey) {
    if (!sourceKey || !targetKey) return;
    const shortlist = ensureShortlist(sourceKey);
    if (!shortlist.includes(targetKey)) shortlist.push(targetKey);
  }

  function loadEditorState(key) {
    if (!key) {
      sound.allowEmpty = false;
      $('soundTarget').value = '';
      return;
    }
    const staged = stagedFor('sounds');
    if (staged.has(key)) {
      const val = staged.get(key);
      if (val === '') {
        sound.allowEmpty = true;
        $('soundTarget').value = '';
      } else {
        sound.allowEmpty = false;
        $('soundTarget').value = val;
        addToShortlist(key, val);
      }
    } else {
      sound.allowEmpty = false;
      $('soundTarget').value = savedValue(key);
    }
    ensureShortlist(key);
  }

  function chooseTarget(targetKey) {
    const source = $('soundSource').value.trim();
    sound.allowEmpty = false;
    $('soundTarget').value = targetKey;
    if (source && targetKey) addToShortlist(source, targetKey);
    renderPreview();
    renderDecisionBar();
    renderShortlist();
  }

  function revertChoice() {
    const source = $('soundSource').value.trim();
    unstageKey('sounds', source);
    sound.allowEmpty = false;
    $('soundTarget').value = savedValue(source);
    syncStagedPreview('sounds');
    renderEditor();
    renderDiffList();
  }

  function sortEntries(entries) {
    return [...entries].sort((a, b) => Number(!b.value) - Number(!a.value) || a.key.localeCompare(b.key));
  }

  function firstDisplayedOpenSound() {
    const open = allEntries().filter(entry => !entry.value);
    if (open.length === 0) return null;
    if (!$('soundGroupFamilies').checked) return sortEntries(open)[0];
    const families = [...new Set(open.map(entry => parseKey(entry.key).family))].sort((a, b) => a.localeCompare(b));
    const topOpen = open.filter(entry => parseKey(entry.key).family === families[0]);
    return sortEntries(topOpen)[0] || null;
  }

  function renderClipsHtml(side, key, prefix) {
    const clips = (eventMeta(side, key) || {}).clips || [];
    if (clips.length === 0) return '';
    const label = clips.length === 1 ? '1 clip' : clips.length + ' clips';
    return '<details class="disclosure">' +
      '<summary>' + label + '</summary>' +
      '<div class="chips" style="margin-top: 6px;">' +
        clips.map((clip, idx) =>
          '<button class="play-button" data-clip-side="' + side + '" data-clip-key="' + escapeHtml(key) + '" data-clip-idx="' + idx + '" type="button" aria-label="Play ' + escapeHtml(prefix) + ' clip ' + (idx + 1) + '"' +
          (clip.hash ? '' : ' disabled') + '><span>▶ Clip ' + (idx + 1) +
          (clip.pitch && clip.pitch !== 1 ? ' · ' + clip.pitch + 'x' : '') +
          '</span></button>'
        ).join('') +
      '</div>' +
    '</details>';
  }

  function wireClipButtons(container) {
    container.querySelectorAll('[data-clip-idx]').forEach(button => {
      button.addEventListener('click', event => {
        event.stopPropagation();
        play(button.dataset.clipSide, button.dataset.clipKey, Number(button.dataset.clipIdx), button).catch(showError);
      });
    });
  }

  function renderDatalists() {
    const sourceKeys = mapping().source && mapping().source.length > 0
      ? mapping().source
      : Object.keys((sound.meta && sound.meta.sourceEvents) || {}).sort((a, b) => a.localeCompare(b));
    $('soundSourceKeys').innerHTML = optionHtml(sourceKeys);
    $('soundTargetKeys').innerHTML = optionHtml(allTargets());
  }

  function renderEntryHtml(entry, isSelected) {
    const sub = (eventMeta('source', entry.key) || {}).subtitle || '';
    const staged = stagedFor('sounds');
    const isStaged = staged.has(entry.key);
    let statusHtml;
    if (isStaged) {
      const stagedVal = staged.get(entry.key);
      statusHtml = '<span class="tone-accent">' + (stagedVal ? 'Staged → ' + formatWrappableId(stagedVal) : 'Staged · Silent') + '</span>';
    } else if (entry.value) {
      statusHtml = '<span class="tone-ok">→ ' + formatWrappableId(entry.value) + '</span>';
    } else {
      statusHtml = 'Unmapped';
    }
    const entryClass = isStaged ? ' tone-accent' : (!entry.value ? ' empty-mapping' : '');
    return '<div class="entry' + entryClass + (isSelected ? ' selected' : '') + '" data-sound-key="' + escapeHtml(entry.key) + '"' + (isSelected ? ' aria-current="true"' : '') + '>' +
      '<div class="bar bar-top">' +
        '<code class="wrap-id">' + formatWrappableId(entry.key) + '</code>' +
        '<button class="play-button" data-sound-play-source="' + escapeHtml(entry.key) + '" type="button" aria-label="Play ' + escapeHtml(entry.key) + '"><span>▶</span></button>' +
      '</div>' +
      '<span class="muted">' + statusHtml + (sub ? ' · "' + escapeHtml(sub) + '"' : '') + '</span>' +
    '</div>';
  }

  function renderDiffList() {
    const entries = allEntries();
    const q = $('search').value.trim().toLowerCase();
    const unresolvedOnly = $('soundUnresolvedOnly').checked;
    const groupByFamily = $('soundGroupFamilies').checked;
    const activeSource = $('soundSource').value.trim();
    const staged = stagedFor('sounds');

    const filtered = entries.filter(entry => {
      if (unresolvedOnly && entry.value && !staged.has(entry.key)) return false;
      if (!q) return true;
      const sub = ((eventMeta('source', entry.key) || {}).subtitle || '').toLowerCase();
      const stagedVal = staged.has(entry.key) ? staged.get(entry.key).toLowerCase() : '';
      return entry.key.toLowerCase().includes(q) || entry.value.toLowerCase().includes(q) || stagedVal.includes(q) || sub.includes(q);
    });

    const missing = missingCount();
    $('diffCount').textContent = missing ? missing + ' unmapped' : entries.length + ' sounds';
    const list = $('diffList');
    const scrollTop = list.scrollTop;

    if (!groupByFamily) {
      list.innerHTML = sortEntries(filtered).slice(0, 500)
        .map(entry => renderEntryHtml(entry, entry.key === activeSource)).join('') || '<span class="muted">No matching sounds.</span>';
    } else {
      const grouped = new Map();
      for (const entry of filtered) {
        const family = parseKey(entry.key).family;
        const group = grouped.get(family) || { family, entries: [], empty: 0 };
        group.entries.push(entry);
        if (!entry.value) group.empty++;
        grouped.set(family, group);
      }
      const groups = [...grouped.values()].sort((a, b) =>
        Number(b.empty > 0) - Number(a.empty > 0) || a.family.localeCompare(b.family)
      ).slice(0, 200);

      list.innerHTML = groups.map(group =>
        '<div class="box stack-sm">' +
          '<div class="bar bar-top">' +
            '<code class="wrap-id"><strong>' + formatWrappableId(group.family) + '</strong></code>' +
            '<span class="muted inline">' + (group.empty ? group.empty + ' unmapped' : 'Done') + '</span>' +
          '</div>' +
          sortEntries(group.entries).map(entry => renderEntryHtml(entry, entry.key === activeSource)).join('') +
        '</div>'
      ).join('') || '<span class="muted">No matching sound families.</span>';
    }
    list.scrollTop = scrollTop;

    document.querySelectorAll('[data-sound-key]').forEach(el => {
      el.addEventListener('click', event => {
        if (!event.target.closest('button')) selectSource(el.dataset.soundKey);
      });
    });
    document.querySelectorAll('[data-sound-play-source]').forEach(button => {
      button.addEventListener('click', event => {
        event.stopPropagation();
        play('source', button.dataset.soundPlaySource, -1, button).catch(showError);
      });
    });
  }

  function renderSourceCard() {
    const source = $('soundSource').value.trim();
    const meta = eventMeta('source', source);
    const clipsDetails = $('soundSourceClips');
    if (!source) {
      clipsDetails.classList.add('hidden');
      $('soundSourceSubtitle').textContent = 'Select a sound to inspect its subtitle and clips.';
      $('soundSourceVariants').innerHTML = '';
      return;
    }
    if (!meta) {
      clipsDetails.classList.add('hidden');
      $('soundSourceSubtitle').textContent = 'Sound metadata unavailable.';
      $('soundSourceVariants').innerHTML = '';
      return;
    }

    $('soundSourceSubtitle').textContent = meta.subtitle ? 'Subtitle: "' + meta.subtitle + '"' : 'No subtitle';
    const clips = meta.clips || [];
    if (clips.length > 0) {
      clipsDetails.classList.remove('hidden');
      $('soundSourceClipsSummary').textContent = clips.length === 1 ? '1 clip' : clips.length + ' clips';
      $('soundSourceVariants').innerHTML = clips.map((clip, idx) =>
        '<button class="play-button" data-clip-side="source" data-clip-key="' + escapeHtml(source) + '" data-clip-idx="' + idx + '" type="button" aria-label="Play ' + escapeHtml(source) + ' clip ' + (idx + 1) + '"' +
        (clip.hash ? '' : ' disabled') + '><span>▶ Clip ' + (idx + 1) +
        (clip.pitch && clip.pitch !== 1 ? ' · ' + clip.pitch + 'x' : '') +
        '</span></button>'
      ).join('');
      wireClipButtons($('soundSourceVariants'));
    } else {
      clipsDetails.classList.add('hidden');
      $('soundSourceVariants').innerHTML = '';
    }
  }

  function renderDecisionBar() {
    const source = $('soundSource').value.trim();
    const saved = savedValue(source);
    const chosen = $('soundTarget').value.trim();
    const bar = $('soundDecisionBar');
    const text = $('soundDecisionText');
    const revert = $('soundRevertButton');

    bar.className = 'box bar muted-bg';
    revert.classList.add('hidden');
    if (!source) {
      text.textContent = 'Select a source sound to compare replacements.';
      return;
    }

    if (sound.allowEmpty || (chosen && chosen !== saved)) {
      bar.className = 'box bar tone-accent tinted';
      if (sound.allowEmpty) {
        text.innerHTML = saved ? 'Changing: <code>' + escapeHtml(saved) + '</code> → <strong>Leave silent</strong>' : 'New choice: <strong>Leave silent</strong>';
      } else {
        text.innerHTML = saved ? 'Changing: <code>' + escapeHtml(saved) + '</code> → <code>' + escapeHtml(chosen) + '</code>' : 'New choice: <code>' + escapeHtml(chosen) + '</code>';
      }
      revert.textContent = saved ? 'Revert' : 'Clear';
      revert.classList.remove('hidden');
      return;
    }

    if (saved) {
      bar.className = 'box bar tone-ok tinted';
      text.innerHTML = 'Saved: <code>' + escapeHtml(saved) + '</code>';
      return;
    }
    text.textContent = 'Choose a replacement below or click Leave silent.';
  }

  function renderShortlist() {
    const source = $('soundSource').value.trim();
    const container = $('soundShortlist');
    if (!source) {
      container.innerHTML = '';
      return;
    }
    const shortlist = ensureShortlist(source);
    if (shortlist.length === 0) {
      container.innerHTML = '<span class="muted">No shortlisted candidates yet. Pin from suggestions below or add one above.</span>';
      return;
    }

    const saved = savedValue(source);
    const chosen = sound.allowEmpty ? '' : $('soundTarget').value.trim();
    container.innerHTML = shortlist.map((target, index) => {
      const subInfo = analyzeSubtitle(source, target);
      const isSaved = target === saved;
      const isNewChoice = chosen !== '' && target === chosen && chosen !== saved;
      const isSelected = chosen !== '' && target === chosen;
      const keyNum = index < 8 ? String(index + 2) : '';
      const boxTone = isNewChoice ? ' tone-accent tinted' : (isSaved ? ' tone-ok tinted' : '');
      const aria = keyNum ? 'Play ' + target + ', ' + keyNum + ' key' : 'Play ' + target;
      const stateBadge = isNewChoice
        ? '<span class="badge tone-accent">New choice</span>'
        : (isSaved ? '<span class="badge tone-ok">Saved</span>' : '');
      return '<div class="box stack-sm' + boxTone + '">' +
        '<div class="item-row">' +
          '<button class="play-button" data-shortlist-play-idx="' + index + '" data-shortlist-play="' + escapeHtml(target) + '" type="button" aria-label="' + escapeHtml(aria) + '">' +
            '<span>▶</span>' +
            (keyNum ? '<kbd class="kbd" aria-hidden="true">' + keyNum + '</kbd>' : '') +
          '</button>' +
          '<code class="truncate">' + escapeHtml(target) + '</code>' +
          '<button class="' + (isSelected ? 'primary' : '') + '" data-shortlist-use="' + escapeHtml(target) + '" type="button"' + (isSelected ? ' disabled' : '') + '>' +
            (isSelected ? 'Selected' : 'Use') +
          '</button>' +
          '<button class="icon-button" data-shortlist-remove="' + escapeHtml(target) + '" type="button" aria-label="Remove ' + escapeHtml(target) + ' from shortlist">×</button>' +
        '</div>' +
        '<div class="chips">' + stateBadge + '<span class="badge ' + subInfo.tone + '">' + escapeHtml(subInfo.label) + '</span></div>' +
        renderClipsHtml('target', target, target) +
      '</div>';
    }).join('');

    container.querySelectorAll('[data-shortlist-play]').forEach(button => {
      button.addEventListener('click', () => play('target', button.dataset.shortlistPlay, -1, button).catch(showError));
    });
    container.querySelectorAll('[data-shortlist-use]').forEach(button => {
      button.addEventListener('click', () => chooseTarget(button.dataset.shortlistUse));
    });
    container.querySelectorAll('[data-shortlist-remove]').forEach(button => {
      button.addEventListener('click', () => {
        sound.shortlists.set(source, ensureShortlist(source).filter(item => item !== button.dataset.shortlistRemove));
        renderShortlist();
        renderCandidates();
      });
    });
    wireClipButtons(container);
  }

  function renderCandidates() {
    const source = $('soundSource').value.trim();
    if (!source) {
      $('soundCandidatesCount').textContent = '';
      $('soundCandidates').innerHTML = '<span class="muted">Select a source sound to browse suggestions.</span>';
      return;
    }

    const chosen = sound.allowEmpty ? '' : $('soundTarget').value.trim();
    const shortlistSet = new Set(ensureShortlist(source));
    const candidates = rankCandidates(source, false);
    $('soundCandidatesCount').textContent = candidates.length === 1 ? '1 sound' : candidates.length + ' sounds';
    $('soundCandidates').innerHTML = candidates.map(item => {
      const pinned = shortlistSet.has(item.target);
      const isChosen = chosen && item.target === chosen;
      return '<div class="box item-row align-top' + (isChosen ? ' tone-accent' : '') + '">' +
        '<button class="play-button" data-play-target="' + escapeHtml(item.target) + '" type="button" aria-label="Play ' + escapeHtml(item.target) + '"><span>▶</span></button>' +
        '<div class="stack-sm">' +
          '<code class="truncate">' + escapeHtml(item.target) + '</code>' +
          '<div class="chips">' +
            '<span class="badge ' + item.subtitleInfo.tone + '">' + escapeHtml(item.subtitleInfo.label) + '</span>' +
            item.reasons.map(reason => '<span class="badge tone-accent">' + escapeHtml(reason) + '</span>').join('') +
          '</div>' +
        '</div>' +
        '<button data-pin-target="' + escapeHtml(item.target) + '" type="button"' + (pinned ? ' disabled' : '') + '>' + (pinned ? 'Pinned' : '+ Compare') + '</button>' +
        '<button data-use-target="' + escapeHtml(item.target) + '" type="button">Use</button>' +
      '</div>';
    }).join('') || '<span class="muted">No matching target sounds. Try unchecking Same action or clearing filters.</span>';
  }

  function renderEditor() {
    renderSourceCard();
    renderDecisionBar();
    renderShortlist();
    renderCandidates();
  }

  function selectSource(key) {
    $('soundSource').value = key;
    loadEditorState(key);
    renderEditor();
    if (state.activeTab === 'sounds') syncSelectedDiffEntry(key);
    syncStagedPreview('sounds');
  }

  function updateAssetNotice() {
    const notice = $('soundAssetNotice');
    if (!sound.meta) {
      notice.classList.add('hidden');
      return;
    }
    const pending = (!sound.meta.fromSubtitlesCached && sound.meta.fromAssetVersion) || (!sound.meta.toSubtitlesCached && sound.meta.toAssetVersion);
    const warnings = [sound.meta.fromWarning, sound.meta.toWarning].filter(Boolean);
    if (pending) {
      notice.textContent = 'Loading subtitles...';
      notice.classList.remove('hidden');
    } else if (warnings.length > 0) {
      notice.textContent = warnings.join('; ');
      notice.classList.remove('hidden');
    } else {
      notice.textContent = '';
      notice.classList.add('hidden');
    }
  }

  async function fetchSubtitles(versionId) {
    if (!versionId || sound.subtitlesInFlight.has(versionId)) return;
    sound.subtitlesInFlight.add(versionId);
    try {
      const response = await fetch('/api/sounds/subtitles?version=' + encodeURIComponent(versionId));
      const body = await response.json();
      if (!response.ok || !sound.meta) return;
      const translations = body.subtitles || {};
      const applyTranslations = events => {
        if (!events) return;
        for (const event of Object.values(events)) {
          if (event.subtitleKey && translations[event.subtitleKey]) {
            event.subtitle = translations[event.subtitleKey];
          }
        }
      };
      if (sound.meta.fromAssetVersion === versionId) applyTranslations(sound.meta.sourceEvents);
      if (sound.meta.toAssetVersion === versionId) applyTranslations(sound.meta.targetEvents);
      buildSoundIndex();
      renderDiffList();
      renderEditor();
    } finally {
      sound.subtitlesInFlight.delete(versionId);
      if (sound.meta) {
        if (sound.meta.fromAssetVersion === versionId) sound.meta.fromSubtitlesCached = true;
        if (sound.meta.toAssetVersion === versionId) sound.meta.toSubtitlesCached = true;
        updateAssetNotice();
      }
    }
  }

  async function loadMetadata() {
    if (!state.from || !state.to) return;
    const params = new URLSearchParams({
      from: state.from,
      to: state.to,
      fromAsset: sound.fromAsset,
      toAsset: sound.toAsset
    });
    const response = await fetch('/api/sounds/metadata?' + params.toString());
    const body = await response.json();
    if (!response.ok) throw new Error(body.error || 'Failed to load sound metadata');

    sound.meta = body;
    sound.metaPair = pairKey({ from: state.from, to: state.to }) + '|' + sound.fromAsset + '|' + sound.toAsset;
    buildSoundIndex();
    $('soundFromAsset').placeholder = body.fromAssetVersion || 'auto';
    $('soundToAsset').placeholder = body.toAssetVersion || 'auto';
    $('soundAssetSummary').textContent = body.fromAssetVersion || body.toAssetVersion
      ? 'Audio versions (' + (body.fromAssetVersion || '?') + ' → ' + (body.toAssetVersion || '?') + ')'
      : 'Audio versions';
    $('soundAssetVersions').innerHTML = optionHtml(body.availableAssetVersions || []);
    updateAssetNotice();

    renderDatalists();
    renderDiffList();
    renderEditor();

    if (!body.fromSubtitlesCached && body.fromAssetVersion) fetchSubtitles(body.fromAssetVersion).catch(showError);
    if (!body.toSubtitlesCached && body.toAssetVersion) fetchSubtitles(body.toAssetVersion).catch(showError);
  }

  $('soundSource').addEventListener('input', () => {
    const key = $('soundSource').value.trim();
    loadEditorState(key);
    renderEditor();
    if (state.activeTab === 'sounds') syncSelectedDiffEntry(key);
  });
  $('soundSourcePlay').addEventListener('click', () => {
    play('source', $('soundSource').value.trim(), -1, $('soundSourcePlay')).catch(showError);
  });
  $('soundEmptyButton').addEventListener('click', () => {
    const source = $('soundSource').value.trim();
    if (!source) {
      status.className = 'status error';
      status.textContent = 'Select a source sound first';
      return;
    }
    sound.allowEmpty = true;
    $('soundTarget').value = '';
    renderPreview();
    renderDecisionBar();
    renderShortlist();
  });
  $('soundRevertButton').addEventListener('click', revertChoice);
  $('soundShortlistAdd').addEventListener('click', () => {
    const source = $('soundSource').value.trim();
    const target = $('soundShortlistInput').value.trim();
    if (!source || !target) return;
    addToShortlist(source, target);
    $('soundShortlistInput').value = '';
    renderShortlist();
    renderCandidates();
  });
  $('soundCandidateSearch').addEventListener('input', renderCandidates);
  $('soundSameAction').addEventListener('change', renderCandidates);
  $('soundSubtitleFilter').addEventListener('change', renderCandidates);
  $('soundCandidates').addEventListener('click', event => {
    const playBtn = event.target.closest('[data-play-target]');
    if (playBtn) {
      play('target', playBtn.dataset.playTarget, -1, playBtn).catch(showError);
      return;
    }
    const pinBtn = event.target.closest('[data-pin-target]');
    if (pinBtn) {
      addToShortlist($('soundSource').value.trim(), pinBtn.dataset.pinTarget);
      renderShortlist();
      renderCandidates();
      return;
    }
    const useBtn = event.target.closest('[data-use-target]');
    if (useBtn) {
      chooseTarget(useBtn.dataset.useTarget);
    }
  });
  $('soundUnresolvedOnly').addEventListener('change', renderDiffList);
  $('soundGroupFamilies').addEventListener('change', renderDiffList);
  $('soundReloadAssetsButton').addEventListener('click', () => {
    sound.fromAsset = $('soundFromAsset').value.trim();
    sound.toAsset = $('soundToAsset').value.trim();
    loadMetadata().catch(showError);
  });

  return {
    missingCount,
    renderDatalists,
    renderDiffList,
    renderEditor,
    invalidateHints() {
      sound.hintCache = null;
    },
    onPairChanged(pairChanged) {
      sound.hintCache = null;
      sound.allowEmpty = false;
      $('soundSource').value = '';
      $('soundTarget').value = '';
      $('soundShortlistInput').value = '';
      if (pairChanged) {
        sound.fromAsset = '';
        sound.toAsset = '';
        $('soundFromAsset').value = '';
        $('soundToAsset').value = '';
        $('soundAssetSummary').textContent = 'Audio versions';
        sound.shortlists.clear();
        stopPlayback();
      }
    },
    onTabEnter() {
      const targetKey = pairKey({ from: state.from, to: state.to }) + '|' + sound.fromAsset + '|' + sound.toAsset;
      if (sound.metaPair !== targetKey || !sound.meta) {
        loadMetadata().catch(showError);
      }
      if (!$('soundSource').value.trim()) {
        const firstOpen = firstDisplayedOpenSound();
        if (firstOpen) selectSource(firstOpen.key);
      }
    },
    clearRule() {
      $('soundCandidateSearch').value = '';
      $('soundShortlistInput').value = '';
      revertChoice();
      status.textContent = '';
    },
    clearAllStaged() {
      clearStagedEntries('sounds');
      syncStagedPreview('sounds');
      loadEditorState($('soundSource').value.trim());
      renderEditor();
      renderDiffList();
      status.className = 'status';
      status.textContent = 'Staged preview cleared';
    },
    generatePreview() {
      const source = $('soundSource').value.trim();
      const target = $('soundTarget').value.trim();
      if (!source) throw new Error('Select a source sound');
      if (!target && !sound.allowEmpty) throw new Error('Choose a replacement or click Leave silent');
      return { [source]: target };
    },
    savedValue,
    advanceToNextUnresolved(afterKey) {
      const nextKey = nextUnresolvedKey(allEntries().filter(entry => !entry.value).map(entry => entry.key), afterKey);
      if (nextKey) selectSource(nextKey);
    },
    handleKeydown(event) {
      if (event.key === '1') {
        event.preventDefault();
        play('source', $('soundSource').value.trim(), -1, $('soundSourcePlay')).catch(showError);
        return true;
      }
      if (event.key >= '2' && event.key <= '9') {
        const source = $('soundSource').value.trim();
        const idx = Number(event.key) - 2;
        const shortlist = source ? ensureShortlist(source) : [];
        if (idx < shortlist.length) {
          event.preventDefault();
          play('target', shortlist[idx], -1, document.querySelector('[data-shortlist-play-idx="' + idx + '"]')).catch(showError);
        }
        return true;
      }
      if (event.key === 's' || event.key === 'S') {
        event.preventDefault();
        $('soundEmptyButton').click();
        return true;
      }
      return false;
    },
    handleEnter(input) {
      if (input.id === 'soundShortlistInput') {
        $('soundShortlistAdd').click();
        return true;
      }
      if (input.id === 'soundFromAsset' || input.id === 'soundToAsset') {
        $('soundReloadAssetsButton').click();
        return true;
      }
      if (input.id !== 'soundCandidateSearch' && input.closest('#soundRule')) {
        renderPreview();
        return true;
      }
      return false;
    }
  };
};
