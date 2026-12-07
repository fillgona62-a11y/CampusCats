import { api, back, busy, esc, head, icon, img, notice } from './ui.js';
import { bestAt, chooseMapPoint, locateAccurate, locationSummary, locationUpload, pointFrom, watchFixes } from './campus-map.js';
const campusMinute = new Intl.DateTimeFormat('sv-SE', {
    timeZone: 'Asia/Shanghai', year: 'numeric', month: '2-digit', day: '2-digit',
    hour: '2-digit', minute: '2-digit', hourCycle: 'h23',
});
const dateField = date => campusMinute.format(date).replace(' ', 'T');

const maximumSide = 1600;
const fullBox = [0, 0, 1, 1];
const canvas = (w, h) => Object.assign(document.createElement('canvas'), { width: w, height: h });
function bitmapFrame(source, w, h) {
    const ratio = Math.min(1, maximumSide / Math.max(w, h));
    const frame = canvas(Math.max(1, Math.round(w * ratio)), Math.max(1, Math.round(h * ratio)));
    const ctx = frame.getContext('2d');
    ctx.fillStyle = '#fff';
    ctx.fillRect(0, 0, frame.width, frame.height);
    ctx.drawImage(source, 0, 0, frame.width, frame.height);
    return frame;
}
function qualityHints(source, box = fullBox) {
    const w = source.videoWidth || source.width, h = source.videoHeight || source.height;
    if (!w || !h)
        return [];
    const hints = [], [x, y, bw, bh] = box;
    if (Math.min(w * bw, h * bh) < 150)
        hints.push('猫在画面里偏小，尽量让脸或侧身占据更多画面。');
    const thumb = canvas(88, 88), ctx = thumb.getContext('2d', { willReadFrequently: true });
    ctx.drawImage(source, x * w, y * h, bw * w, bh * h, 0, 0, 88, 88);
    const pixels = ctx.getImageData(0, 0, 88, 88).data;
    const luma = new Float32Array(88 * 88);
    let sum = 0, edge = 0;
    for (let i = 0; i < luma.length; i++) {
        const p = i * 4;
        luma[i] = .2126 * pixels[p] + .7152 * pixels[p + 1] + .0722 * pixels[p + 2];
        sum += luma[i];
    }
    for (let y = 1; y < 87; y++)
        for (let x = 1; x < 87; x++) {
            const i = y * 88 + x;
            edge += (luma[i - 1] + luma[i + 1] + luma[i - 88] + luma[i + 88] - 4 * luma[i]) ** 2;
        }
    const mean = sum / luma.length;
    if (mean < 48)
        hints.push('光线较暗，请换个明亮角度。');
    if (mean > 220)
        hints.push('画面偏亮，请避开逆光或强光。');
    if (edge / (86 * 86) < 55)
        hints.push('可见纹理较少，请稳住手机，尝试拍清脸部或侧身花纹。');
    return hints;
}
function cropData(frame, [x, y, w, h]) {
    const scale = Math.min(1, 420 / Math.max(w * frame.width, h * frame.height));
    const crop = canvas(Math.max(1, Math.round(frame.width * w * scale)), Math.max(1, Math.round(frame.height * h * scale)));
    crop.getContext('2d').drawImage(frame, x * frame.width, y * frame.height, w * frame.width, h * frame.height, 0, 0, crop.width, crop.height);
    return crop.toDataURL('image/jpeg', .85);
}
function resizedDataUrl(sourceCanvas, maxSide, quality = .82) {
    if (!sourceCanvas) return '';
    const w = sourceCanvas.width, h = sourceCanvas.height;
    const ratio = Math.min(1, maxSide / Math.max(w, h));
    if (ratio >= 0.999) return sourceCanvas.toDataURL('image/jpeg', quality);
    const out = canvas(Math.max(1, Math.round(w * ratio)), Math.max(1, Math.round(h * ratio)));
    out.getContext('2d').drawImage(sourceCanvas, 0, 0, out.width, out.height);
    return out.toDataURL('image/jpeg', quality);
}
function newRequestId() {
    return globalThis.crypto?.randomUUID?.() || `${Date.now()}-${Math.random().toString(36).slice(2)}-${Math.random().toString(36).slice(2)}`;
}
function recordBadge(rs) {
    if (!rs) return '';
    const map = {
        not_a_cat: ['danger', '非猫咪画面'],
        poor_quality: ['empty', '请补拍清晰照片'],
        ambiguous: ['possible', '身份待核对'],
        weak_candidate: ['weak', '外观弱相似 · 注意区分异猫'],
        possible_match: ['possible', '疑似已在库'],
        no_candidate: ['empty', '暂未找到相似档案'],
        no_reference: ['empty', '暂无参考库']
    };
    const [cls, label] = map[rs.status] || ['empty', '待比对'];
    return `<div class="record-box ${cls}"><span class="record-badge ${cls}">${label}</span><p>${esc(rs.summary || '')}</p></div>`;
}
const identityPercent = new Intl.NumberFormat('zh-CN', {style: 'percent', maximumFractionDigits: 2});

function identityEstimateCard(estimate, lookupOnly) {
    if (!estimate?.choices?.length) return '';
    const chosen = estimate.choices.find(choice => String(choice.key) === String(estimate.choice));
    const decision = {
        existing: chosen ? `预计归入「${chosen.name}」` : '预计归入已有档案',
        new: lookupOnly ? '系统倾向判定为新猫' : '预计自动建档，首位发现者可命名',
        poll: lookupOnly ? '身份待辨认' : '预计提交至论坛投票'
    }[estimate.decision];
    const choices = estimate.choices.filter(choice => Number.isFinite(choice.weight)).sort((a, b) => b.weight - a.weight);
    return `<div class="record-identity"><h4>身份判定</h4>${decision ? `<p>${esc(decision)}</p>` : ''}
        <dl>${choices.map(choice => `<div><dt>${esc(choice.name)}</dt><dd>${choice.weight > .60 && choice.weight < .60005 ? '略高于 60%' : identityPercent.format(choice.weight)}</dd></div>`).join('')}</dl>
        ${estimate.calibrated ? '' : '<small>模型估计</small>'}</div>`;
}

function aiProfileCard(ai) {
    if (!ai) return '';
    const neuter = ai.neutered_hint === 'yes' ? '疑似可见剪耳绝育标记' : ai.neutered_hint === 'no' ? '未见明显剪耳' : '';
    const chips = [...(ai.features || []), ...(neuter ? [neuter] : [])];
    return `<div class="ai-profile-card"><div class="ai-profile-head"><strong>品种与花色参考</strong><span class="ai-tag">联合识别</span></div>
    <p><strong>推测品种：</strong>${esc(ai.breed || '未知')}　<strong>花色：</strong>${esc(ai.coat || '待补充')}</p>
    ${chips.length ? `<div class="ai-chips">${chips.map(c => `<span>${esc(c)}</span>`).join('')}</div>` : ''}
    ${ai.summary ? `<p class="hint">${esc(ai.summary)}</p>` : ''}</div>`;
}
export function capturePage(main, onSuccess, {saveLocal, draft, reference, lookupOnly = false} = {}) {
    const title = lookupOnly ? '照片查查' : reference ? '补一条日记' : '拍照记录';
    const description = lookupOnly ? '拍照或选图，比对校园图鉴并查看花色。' :
        saveLocal ? '可将照片存为本机草稿，也可以点「照片查查」联网比对。' : '用照片记录一次校园猫目击。';
    main.innerHTML = `<div class="journal-layout journal-record">
    <div class="journal-topline">${back(draft ? '#device' : reference ? '#journal/' + Number(reference.id) : '#home', draft ? '本机草稿' : reference ? '猫咪日记' : '返回首页')}</div>
    ${head(title, reference ? '' : description)}
    <section class="surface record-camera">
    ${reference ? `<a class="record-reference" href="#journal/${Number(reference.id)}">${img(reference.thumbnail_url, '', 'class="journal-avatar"')}<div><span>参考档案</span><strong>${esc(reference.name)}</strong></div>${icon('chevron')}</a>` : ''}
    <p>尽量拍清脸部或侧身花纹。同框时，可以分别框出每只猫。</p>
    <div class="actions record-camera-actions"><button type="button" class="btn" id="live-start">${icon('camera')}打开相机</button><button type="button" class="btn light" id="choose">${icon('image')}从相册选取</button></div>
    ${saveLocal ? '' : `<label class="record-cloud-consent"><input type="checkbox" id="use-cloud" aria-labelledby="cloud-photo-label" aria-describedby="cloud-photo-details"><span><strong id="cloud-photo-label">允许云端识别</strong><small id="cloud-photo-details">将本次照片和候选参考照发给云端模型共同辨认。</small></span></label>`}
    <input id="file" type="file" accept="image/*" hidden><input id="native" type="file" accept="image/*" capture="environment" hidden>
    <div id="live-panel" hidden><hr class="divider"><video class="live" id="viewfinder" autoplay muted playsinline></video><p id="live-quality" class="advice" role="status"></p><div class="actions"><button id="shutter" class="btn">拍下照片</button><button id="live-stop" class="btn light">关闭相机</button></div></div>
    <p id="file-error" class="form-error" role="alert"></p><button id="native-fallback" class="btn light" hidden>调用系统相机</button></section>
    <form id="capture-form" class="record-form" hidden><h2>这次遇见</h2>
    <div class="capture-stage"><div class="target-stage" id="stage" aria-describedby="mark-help"><img id="preview" alt="本次目击照片" draggable="false"><div class="mark-layer" id="marks"></div></div></div>
    <div class="mark-tools"><button type="button" class="btn light" id="mark-toggle" aria-pressed="false" aria-controls="stage">框选同框猫</button><button type="button" class="btn ghost" id="undo" hidden>撤销上一框</button></div>
    <p id="mark-help" class="hint" aria-live="polite"></p>
    <div class="advice" id="quality" role="status"></div><button type="button" class="btn light" id="identify">${icon('search')}照片查查 · 查重与花色识别</button>
    <p id="lookup-status" role="status" class="hint"></p><div id="results" aria-live="polite"></div><div id="record-fields" ${lookupOnly ? 'hidden inert' : ''}><hr class="divider"><h2>补充目击信息</h2><label class="field"><span>校园区域</span><input name="area" list="capture-areas" required maxlength="60" placeholder="例如，琴园绿地"><small>填写校园区域即可。</small></label><div class="actions" style="margin:-4px 0 10px"><button type="button" class="btn ghost" id="locate-btn">仍在原地，重新定位</button><button type="button" class="btn ghost" id="pick-location">地图选点</button><button type="button" class="btn ghost" id="remove-location" hidden>移除坐标</button></div><p id="geo-status" class="hint" role="status"></p><div id="geo-candidates" class="actions"></div><datalist id="capture-areas"></datalist>
    <label class="field"><span>目击时间（北京时间）</span><input type="datetime-local" name="observed" required></label>
    <label class="field"><span>留一句观察 <small>选填</small></span><textarea name="note" maxlength="800" rows="3" placeholder="它当时在做什么？"></textarea></label>
    <p class="form-error" role="alert"></p><div class="journal-dock"><button type="submit" class="btn">${saveLocal ? '保存到本机' : icon('book') + '预览投稿'}</button></div></div></form>
    ${lookupOnly || saveLocal ? '' : `<dialog class="record-preview" aria-labelledby="record-preview-title">
        <div class="record-preview-head"><h2 id="record-preview-title">公开预览</h2><button type="button" class="btn ghost" id="preview-close">返回编辑</button></div>
        <div id="preview-details"></div><p class="form-error" role="alert"></p>
        <button type="button" class="btn" id="preview-confirm">${icon('camera')}确认投稿</button>
    </dialog>`}</div>`;
    const $ = selector => main.querySelector(selector), form = $('#capture-form'), stage = $('#stage'), marks = $('#marks'), video = $('#viewfinder');
    const consent = $('#use-cloud');
    let stream = null, monitor = null, disposed = false, photo = '', frame = null, boxes = [], start = null, requestId = newRequestId(), revision = 0, acquire = 0, fileVersion = 0;
    let gps = null, observedAt = null, observedField = '';
    let geoVersion = 0, areaEdit = 0, geoRequest = null, closePicker = null, stopFixWatch = null;
    const fixSamples = [], geoEl = $('#geo-status'), suggested = $('#geo-candidates');
    let pendingDecision = null;

    function displayPoint() {
        $('#remove-location').hidden = !gps;
        geoEl.textContent = gps ? locationSummary(gps) : '请输入拍摄地点，或在地图上选点。';
    }

    async function applyPoint(point) {
        gps = point;
        requestId = newRequestId();
        const version = ++geoVersion, editAtRequest = areaEdit;
        suggested.replaceChildren();
        displayPoint();
        try {
            const result = await api('/map/resolve-location', point);
            if (disposed || version !== geoVersion || areaEdit !== editAtRequest) return;
            if (result.area) form.elements.area.value = result.area;
            else if (result.confidence === 'outside') form.elements.area.value = '';
            const messages = {
                approximate: '误差较大，请补充实际地点。',
                ambiguous: '附近有多个候选，请选楼名或修正地图位置。',
                outside: '坐标在校区范围外，请填写实际地点。',
                confirm: '教学区分界为估计，请确认楼区。',
            };
            if (messages[result.confidence]) geoEl.textContent += '。' + messages[result.confidence];
            for (const name of result.candidates || []) {
                const button = document.createElement('button');
                button.type = 'button';
                button.className = 'btn ghost';
                button.textContent = name + '附近';
                button.onclick = () => {
                    form.elements.area.value = button.textContent;
                    areaEdit++;
                    requestId = newRequestId();
                };
                suggested.append(button);
            }
            requestId = newRequestId();
        } catch {
            if (!disposed && version === geoVersion) geoEl.textContent += '。可手动补充附近楼名和方向。';
        }
    }

    async function requestLocation() {
        if (lookupOnly || disposed || !photo) return;
        geoRequest?.abort();
        const request = new AbortController();
        geoRequest = request;
        geoEl.textContent = '正在高精度定位…';
        try {
            const fix = await locateAccurate({ signal: request.signal });
            if (!disposed && geoRequest === request) await applyPoint(fix);
        } catch (error) {
            if (disposed || geoRequest !== request || error.name === 'AbortError') return;
            displayPoint();
            geoEl.textContent += error.code === 1 ? ' 位置权限未开启。' : ' 暂时无法取得精确定位。';
        }
    }

    function resetPlace() {
        geoRequest?.abort();
        geoRequest = null;
        geoVersion++;
        gps = null;
        suggested.replaceChildren();
        displayPoint();
    }
    let drawing = false, pointerId = null;
    const targets = () => boxes.length ? boxes : [fullBox];
    function stopCamera() {
        acquire++;
        clearInterval(monitor);
        stopFixWatch?.();
        stopFixWatch = null;
        fixSamples.length = 0;
        stream?.getTracks().forEach(t => t.stop());
        stream = null;
        video.srcObject = null;
        $('#live-panel').hidden = true;
    }
    function mark(box, label, extra = '') {
        const [x, y, w, h] = box;
        return `<span class="boxmark ${extra}" style="left:${x * 100}%;top:${y * 100}%;width:${w * 100}%;height:${h * 100}%"><b>${label}</b></span>`;
    }
    function draw(draft = null) {
        marks.innerHTML = boxes.map((box, i) => mark(box, i + 1)).join('') + (draft ? mark(draft, boxes.length + 1, 'temp') : '');
    }
    function setDrawing(active) {
        drawing = active;
        start = null;
        if (pointerId !== null && stage.hasPointerCapture(pointerId)) stage.releasePointerCapture(pointerId);
        pointerId = null;
        stage.classList.toggle('drawing', active);
        const toggle = $('#mark-toggle');
        toggle.setAttribute('aria-pressed', String(active));
        toggle.textContent = active ? '取消框选' : boxes.length ? '再框一只' : '框选同框猫';
        toggle.disabled = boxes.length >= 8;
        $('#undo').hidden = !boxes.length;
        $('#mark-help').textContent = active ? '在照片上沿对角拖动，松手完成一个框。' :
            boxes.length ? `已标记 ${boxes.length} 只猫。` : '单只猫可直接使用整张照片。';
        draw();
    }
    function update() {
        revision++;
        pendingDecision = null;
        requestId = newRequestId();
        $('#results').replaceChildren();
        $('#identify').disabled = false;
        const submitBtn = form.querySelector('[type=submit]');
        if (submitBtn) submitBtn.disabled = false;
        $('#lookup-status').textContent = '';
        setDrawing(false);
        $('#quality').textContent = '';
    }
    function autoDetectAndIdentify(version) {
        if (!disposed && version === revision && consent?.checked) return identify('auto');
    }
    function useFrame(next, capturedAt = null, fix = null) {
        resetPlace();
        form.elements.area.value = '';
        observedAt = capturedAt;
        observedField = capturedAt ? dateField(capturedAt) : '';
        form.elements.observed.value = observedField;
        frame = next;
        photo = frame.toDataURL('image/jpeg', .86);
        boxes = [];
        start = null;
        $('#preview').src = photo;
        form.hidden = false;
        $('#file-error').textContent = '';
        update();
        if (fix) void applyPoint(fix);
        else if (!lookupOnly) geoEl.textContent = capturedAt
            ? '拍摄时未取得精确位置，可在原地重试或地图选点。'
            : '请补充原拍摄时间与地点。';
    }
    function refCaption(cat) {
        const breed = cat.breed_status === 'verified' ? ` · ${esc(cat.breed)}（已核验）` : '';
        return `候选参考照 · ${esc(cat.name)}${breed}`;
    }
    function vlmCompareCard(vc) {
        if (!vc || vc.source !== 'vlm') return '';
        const labelMap = { same_cat: '视觉比对 · 疑似同一只', different_cat: '视觉比对 · 存在明显差异', uncertain: '视觉比对 · 证据不足' };
        const verdict = vc.confidence >= 0.55 ? vc.verdict : 'uncertain';
        const tone = verdict === 'same_cat' ? 'ok' : verdict === 'different_cat' ? 'warn' : 'muted';
        const matchList = (vc.matching_features || []).length ? `<p class="meta">一致特征：${vc.matching_features.map(esc).join('、')}</p>` : '';
        const diffList = (vc.differences || []).length ? `<p class="meta">差异/待核对：${vc.differences.map(esc).join('、')}</p>` : '';
        return `<div class="surface" style="margin:10px 0;padding:12px 14px"><p><strong class="pill ${tone}">${labelMap[verdict] || '视觉复核'}</strong></p>${vc.reason ? `<p style="margin-top:6px">${esc(vc.reason)}</p>` : ''}${matchList}${diffList}</div>`;
    }
    function previewResults(data) {
        $('#results').innerHTML = '<hr class="divider"><h2>识别结果</h2>' + data.results.map((r, i) => {
            const cats = r.candidates || [], warnings = r.warnings || r.quality || [];
            const estimate = r.identity_estimate;
            const currentCandidate = Math.max(0, cats.findIndex(cat => String(cat.id) === String(estimate?.choice)));
            const reference = cats[currentCandidate];
            return `<section class="sheet"><h3>照片 ${i + 1}</h3>
                ${estimate?.decision ? '' : recordBadge(r.record_status)}${identityEstimateCard(estimate, lookupOnly)}
                ${vlmCompareCard(r.vlm_compare)}${aiProfileCard(r.ai_profile)}
                <div class="compare"><figure>${img(cropData(frame, r.box), '本次取景')}<figcaption>本次取景</figcaption></figure>
                ${reference ? `<figure id="ref-${i}">${img(reference.photo_url, reference.name)}<figcaption>${refCaption(reference)}</figcaption></figure>` : ''}</div>
                ${warnings.length ? `<p class="advice">${esc(warnings.join(' '))}</p>` : ''}
                ${cats.length > 1 ? `<label class="field"><span>查看候选参考照</span><select data-ref="${i}">${cats.map((cat, j) => `<option value="${j}" ${j === currentCandidate ? 'selected' : ''}>${esc(cat.name)} · ${esc(cat.coat || '花色待补')}</option>`).join('')}</select></label>` : ''}
                <div class="actions"><button type="button" class="btn ghost" data-ask-agent="${i}">问问猫猫助手</button></div></section>`;
        }).join('');
        $('#results').querySelectorAll('[data-ref]').forEach(select => select.onchange = () => {
            const index = Number(select.dataset.ref), cat = data.results[index].candidates[Number(select.value)];
            $(`#ref-${index}`).innerHTML = img(cat.photo_url, cat.name) + `<figcaption>${refCaption(cat)}</figcaption>`;
        });
        $('#results').querySelectorAll('[data-ask-agent]').forEach(b => b.onclick = () => {
            const i = Number(b.dataset.askAgent), r = data.results[i];
            const top = r.identity_estimate?.decision === 'existing'
                ? r.candidates?.find(cat => String(cat.id) === String(r.identity_estimate.choice))
                : r.record_status?.status === 'possible_match' ? r.candidates?.[0] : null;
            const parts = [];
            if (top) parts.push(`刚查图最像「${top.name}」`);
            if (r.ai_profile?.coat) parts.push(`花色初判为${r.ai_profile.coat}`);
            if (r.ai_profile?.breed && r.ai_profile.breed !== '未知') parts.push(`推测品种${r.ai_profile.breed}`);
            const prompt = (parts.length ? parts.join('，') + '。' : '刚拍到一只校园猫，') + '请帮我查查它的历史目击、常出没区域和辨认特征。';
            window.dispatchEvent(new CustomEvent('campuscats:ask-agent', { detail: { prompt } }));
        });
    }
    function showUnclear() {
        $('#results').innerHTML = '<p class="advice">暂时无法确认。可以手动框选主体，或换一张更清楚的照片再试。</p>';
    }
    async function identify(mode = 'manual') {
        if (saveLocal || !frame || pendingDecision === revision) return;
        const feedback = $('#lookup-status');
        if (!consent.checked) {
            feedback.textContent = '勾选「允许云端识别」后即可查图。';
            consent.focus();
            return;
        }
        const version = revision;
        pendingDecision = version;
        const area = form.elements.area.value.trim();
        const idPhoto = lookupOnly ? resizedDataUrl(frame, 1024, 0.82) : photo;
        const payload = { photo: idPhoto, boxes: targets(), area, box_mode: mode, cloud_photo: true, require_combined: true };
        const trigger = $('#identify');
        trigger.disabled = true;
        const submit = form.querySelector('[type=submit]');
        let blockSubmission = submit.disabled;
        submit.disabled = true;
        $('#results').replaceChildren();
        feedback.textContent = '正在联合识别…';
        const slow = setTimeout(() => {
            if (!disposed && version === revision)
                feedback.textContent = lookupOnly ? '仍在辨认，多只猫可能需要更久。' : '仍在辨认，可以继续填写目击信息。';
        }, 3500);
        try {
            const result = await api('/identify', payload);
            if (disposed || version !== revision) return;
            if (result.combined !== true) throw new Error('联合识别暂不可用，请稍后重试。');
            if (Array.isArray(result.detected_boxes)) {
                boxes = result.detected_boxes;
                setDrawing(false);
            }
            blockSubmission = result.results.some(r => r.record_status?.status === 'not_a_cat');
            if (result.detected_boxes?.length === 0 && !result.results.length) blockSubmission = true;
            if (!result.results.length || (blockSubmission && result.results.every(r => r.record_status?.status === 'not_a_cat'))) {
                showUnclear();
                feedback.textContent = '';
                return;
            }
            previewResults(result);
            feedback.textContent = '';
        } catch (error) {
            if (!disposed && version === revision) feedback.textContent = lookupOnly
                ? '联合识别暂不可用，请稍后重试。' : '暂时无法预览识别结果，仍可提交，由系统判定或发起投票。';
        } finally {
            clearTimeout(slow);
            if (!disposed && version === revision) {
                pendingDecision = null;
                trigger.disabled = false;
                submit.disabled = blockSubmission;
            }
        }
    }
    if (!lookupOnly) {
        api('/areas').then(res => {
            if (!disposed && res?.areas?.length) {
                $('#capture-areas').innerHTML = res.areas.map(a => `<option value="${esc(a)}"></option>`).join('');
            }
        }).catch(() => {});
    }
    if (consent) {
        try { consent.checked = sessionStorage.getItem('campuscats:cloud-photo') === 'on'; }
        catch { /* Consent still applies to this page. */ }
        consent.onchange = () => {
            try { sessionStorage.setItem('campuscats:cloud-photo', consent.checked ? 'on' : 'off'); }
            catch { /* Consent still applies to this page. */ }
            if (!frame) return;
            update();
            if (consent.checked) identify(boxes.length ? 'manual' : 'auto');
        };
    }
    $('#identify').onclick = () => identify(boxes.length ? 'manual' : 'auto');
    if (saveLocal) $('#identify').hidden = true;
    $('#locate-btn').onclick = requestLocation;
    $('#pick-location').onclick = () => {
        closePicker?.();
        geoRequest?.abort();
        closePicker = chooseMapPoint(gps, applyPoint);
    };
    $('#remove-location').onclick = () => { resetPlace(); requestId = newRequestId(); };
    form.elements.area.addEventListener('input', () => { areaEdit++; });
    const point = e => {
        const r = stage.getBoundingClientRect();
        return [Math.min(1, Math.max(0, (e.clientX - r.left) / r.width)), Math.min(1, Math.max(0, (e.clientY - r.top) / r.height))];
    };
    const between = (a, b) => [Math.min(a[0], b[0]), Math.min(a[1], b[1]), Math.abs(a[0] - b[0]), Math.abs(a[1] - b[1])];
    $('#mark-toggle').onclick = () => setDrawing(!drawing);
    stage.onpointerdown = e => {
        if (!drawing || !e.isPrimary || e.button !== 0 || pointerId !== null)
            return;
        pointerId = e.pointerId;
        start = point(e);
        stage.setPointerCapture(e.pointerId);
    };
    stage.onpointermove = e => {
        if (start && e.pointerId === pointerId)
            draw(between(start, point(e)));
    };
    stage.onpointercancel = stage.onlostpointercapture = e => {
        if (e.pointerId === pointerId) setDrawing(false);
    };
    stage.onpointerup = e => {
        if (!start || e.pointerId !== pointerId)
            return;
        const b = between(start, point(e));
        start = null;
        if (b[2] >= .04 && b[3] >= .04) {
            boxes.push(b);
            update();
        }
        else {
            setDrawing(false);
            notice('请从猫的一侧拖向对角，框出可辨认的身体部分。');
        }
    };
    $('#undo').onclick = () => {
        boxes.pop();
        update();
    };
    $('#choose').onclick = () => $('#file').click();
    $('#native-fallback').onclick = () => $('#native').click();
    for (const el of [$('#file'), $('#native')])
        el.onchange = async () => {
            const file = el.files[0];
            el.value = '';
            if (!file)
                return;
            const version = ++fileVersion;
            stopCamera();
            const url = URL.createObjectURL(file), image = new Image();
            try {
                image.src = url;
                await image.decode();
                if (!disposed && version === fileVersion) {
                    const curRev = revision + 1;
                    useFrame(bitmapFrame(image, image.naturalWidth, image.naturalHeight));
                    await autoDetectAndIdentify(curRev);
                }
            }
            catch {
                $('#file-error').textContent = '这张图片无法读取，请选择 JPEG、PNG 或 WebP 照片。';
            }
            finally {
                URL.revokeObjectURL(url);
            }
        };
    $('#live-start').onclick = async (e) => {
        if (!navigator.mediaDevices?.getUserMedia) {
            $('#native').click();
            return;
        }
        const button = e.currentTarget;
        await busy(button, async () => {
            stopCamera();
            const attempt = ++acquire;
            try {
                const acquired = await navigator.mediaDevices.getUserMedia({ audio: false, video: { facingMode: { ideal: 'environment' }, width: { ideal: 1280 } } });
                if (disposed || attempt !== acquire) {
                    acquired.getTracks().forEach(t => t.stop());
                    return;
                }
                stream = acquired;
                $('#live-panel').hidden = false;
                video.srcObject = stream;
                await video.play();
                $('#file-error').textContent = '';
                $('#native-fallback').hidden = true;
                if (!lookupOnly) stopFixWatch = watchFixes(fix => {
                    if (fixSamples.length >= 16) fixSamples.shift();
                    fixSamples.push(fix);
                });
                const tick = () => {
                    if (video.readyState < 2)
                        return;
                    $('#live-quality').textContent = qualityHints(video).join(' ') || '请让猫的脸部或侧身进入取景框。';
                };
                tick();
                monitor = setInterval(tick, 850);
            }
            catch {
                stopCamera();
                if (!disposed) {
                    $('#file-error').textContent = '无法打开实时取景。请允许相机权限，或使用系统相机拍照。';
                    $('#native-fallback').hidden = false;
                }
            }
        });
    };
    $('#live-stop').onclick = stopCamera;
    $('#shutter').onclick = async (e) => {
        if (!video.videoWidth) {
            notice('相机正在准备，请稍候。');
            return;
        }
        fileVersion++;
        const curRev = revision + 1;
        const capturedAt = new Date();
        useFrame(bitmapFrame(video, video.videoWidth, video.videoHeight), capturedAt, bestAt(fixSamples, capturedAt));
        stopCamera();
        await autoDetectAndIdentify(curRev);
    };
    form.oninput = e => {
        if (e.target.name)
            requestId = newRequestId();
    };
    form.onsubmit = e => {
        e.preventDefault();
        if (lookupOnly) return;
        const submit = form.querySelector('[type=submit]');
        busy(submit, async () => {
            if (!frame || !photo) throw new Error('请先拍照或选取照片。');
            const entered = form.elements.observed.value;
            const observed = observedAt && entered === observedField ? observedAt : new Date(entered + ':00+08:00');
            if (Number.isNaN(observed.valueOf()) || observed.getTime() > Date.now() + 60000)
                throw new Error('请选择已经发生的目击时间。');
            if (!form.elements.area.value.trim())
                throw new Error('请填写校园区域。');
            const selectedBoxes = targets();
            const payload = {
                photo, boxes: selectedBoxes, area: form.elements.area.value.trim(), note: form.elements.note.value.trim(), request_id: requestId, observed_at: observed.toISOString(),
                ...(!saveLocal ? {community: true, automatic: true, cloud_photo: consent.checked} : {}),
                ...(gps ? locationUpload(gps) : {})
            };
            if (saveLocal) {
                const result = await saveLocal(payload);
                if (!disposed) onSuccess(result);
                return;
            }
            const dialog = $('.record-preview');
            const confirm = $('#preview-confirm');
            const close = $('#preview-close');
            const when = observed.toLocaleString('zh-CN', {timeZone: 'Asia/Shanghai', hour12: false});
            $('#preview-details').innerHTML = `<div class="record-preview-photos">
                ${selectedBoxes.map((box, index) => img(cropData(frame, box), '第 ' + (index + 1) + ' 张猫咪裁图')).join('')}</div>
                <dl><div><dt>目击时间</dt><dd>${esc(when)}</dd></div>
                <div><dt>校园区域</dt><dd>${esc(payload.area)}</dd></div></dl>
                ${payload.note ? `<p class="record-preview-note">${esc(payload.note)}</p>` : ''}
                <p class="hint">身份确认后，目击会出现在校园日记。${payload.cloud_photo ? '身份概率最高的结论超过 60% 时自动处理，其余进入 24 小时投票。' : '本次未开启云端识别，猫咪裁图会发到论坛供注册用户投票，投票持续 24 小时。'}${payload.location ? '身份确认后，详情将显示这里的目击点。' : ''}</p>`;
            dialog.querySelector('.form-error').textContent = '';
            close.onclick = () => dialog.close();
            dialog.oncancel = event => { if (confirm.disabled) event.preventDefault(); };
            confirm.onclick = () => busy(confirm, async () => {
                close.disabled = true;
                try {
                    const result = await api('/sightings', payload);
                    if (!disposed) {
                        dialog.close();
                        onSuccess(result);
                    }
                } finally {
                    close.disabled = false;
                }
            }, dialog);
            dialog.showModal();
        }, form);
    };
    if (draft) {
        const preview = new Image();
        preview.onload = () => {
            if (disposed) return;
            useFrame(bitmapFrame(preview, preview.naturalWidth, preview.naturalHeight));
            photo = draft.photo;
            const savedBoxes = draft.boxes || [];
            boxes = savedBoxes.length === 1 && savedBoxes[0].every((n, i) => n === fullBox[i]) ? [] : savedBoxes.slice();
            update();
            form.elements.area.value = draft.area;
            form.elements.note.value = draft.note;
            const seen = new Date(draft.observed_at);
            if (!Number.isNaN(seen.valueOf())) {
                observedAt = seen;
                observedField = dateField(seen);
                form.elements.observed.value = observedField;
            }
            gps = pointFrom(draft);
            displayPoint();
            requestId = draft.request_id || requestId;
            if (consent?.checked) identify(boxes.length ? 'manual' : 'auto');
        };
        preview.src = draft.photo;
    }
    return () => {
        disposed = true;
        geoRequest?.abort();
        closePicker?.();
        stopCamera();
    };
}
