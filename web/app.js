import { CARE_LABELS, NEUTERED_LABELS, SEX_LABELS, api, back, btn, busy, card, catSearchText, catTags, date, empty, esc, formValues, head, icon, img, notice, status } from './ui.js';
import { drawQr, fitText } from './qrcode.js';
import { capturePage } from './capture.js';
import { albumPage, encounterPage } from './album.js';
import { initAgentWidget } from './agent.js';
import { agentSettings } from './agent-settings.js';
import { surveyPage } from './surveys.js';
import { reviewPage, bindBreed } from './review.js';
import { campusMapPage } from './campus-map.js';
import { communityPage } from './community.js';
import { diaryPage, feedPage } from './journal.js';
import { bindProfile, ownProfile, sharedProfile, unavailableProfile, validProfileToken } from './profile.js';
const installedAndroid = location.pathname === '/_app/index.html';
const main = document.getElementById('content');
let serial = 0, clean = null, session = null, recoveryCode = '', lastFilter = '', filterArea = '', filterTag = '';
let feedScroll = 0, diarySelection = 0, lastFeedPhoto = null, journalTransition = null;
history.scrollRestoration = 'manual';
main.addEventListener('click', event => {
    const link = event.target.closest('a[href^="#journal/"]');
    if (link && main.dataset.page === 'home') lastFeedPhoto = link.querySelector('.journal-photo');
});

let androidAppInfo = null;
function getAndroidAppInfo() {
    if (!installedAndroid) return null;
    if (androidAppInfo) return androidAppInfo;
    try {
        const raw = window.prompt('campuscats-app:info', '');
        if (raw) androidAppInfo = JSON.parse(raw);
    } catch {}
    return androidAppInfo;
}

async function checkAppUpdate(manual = false) {
    if (!installedAndroid) return;
    const local = getAndroidAppInfo();
    try {
        const remote = await api('/app/version');
        if (!local?.versionCode || !remote?.version_code) {
            if (manual) notice('暂时无法读取客户端版本。');
            return;
        }
        const hasNew = Number(remote.version_code) > Number(local.versionCode);
        if (hasNew) {
            const canCheckSigner = Boolean(local.signerSha256 && remote.signer_sha256);
            const incompatible = canCheckSigner && local.signerSha256 !== remote.signer_sha256;
            const instructions = incompatible
                ? '这个版本无法覆盖安装。请先处理本机草稿，再卸载旧版并从官网下载正式包。'
                : canCheckSigner ? '' : '当前版本无法预先核对签名。如果安卓提示无法覆盖，请先处理本机草稿，再重新安装。';
            const confirmText = canCheckSigner ? '下载并更新' : '尝试覆盖安装';
            let bar = document.getElementById('app-update-bar');
            if (!bar) {
                bar = document.createElement('div');
                bar.id = 'app-update-bar';
                bar.className = 'app-update-bar';
                document.querySelector('.mast')?.after(bar);
            }
            const action = incompatible ? btn('#device', '查看本机草稿', 'book') :
                `<button type="button" class="btn" id="app-update-go">${confirmText}</button>`;
            const summary = instructions || remote.notes || '';
            bar.innerHTML = `<div class="shell app-update-inner"><span>客户端新版本 <strong>v${esc(remote.version_name)}</strong>${summary ? ' · ' + esc(summary) : ''}</span><div class="app-update-actions">${action}<button type="button" class="btn ghost" id="app-update-dismiss" aria-label="稍后再说">稍后</button></div></div>`;
            const go = bar.querySelector('#app-update-go');
            if (go) go.onclick = () => window.prompt('campuscats-app:update', remote.apk_url || '/downloads/CampusCats-Android.apk');
            bar.querySelector('#app-update-dismiss').onclick = () => bar.remove();
            if (manual) notice(incompatible ? instructions : `发现新版本 v${remote.version_name}，请查看顶部的更新提示。`);
        } else {
            document.getElementById('app-update-bar')?.remove();
            if (manual) notice(`当前已是最新版客户端（v${local.versionName}）。`);
        }
    } catch {
        if (manual) notice('检查更新失败，请检查网络连接。');
    }
}

function androidUpdateBox() {
    if (!installedAndroid) return '';
    const info = getAndroidAppInfo();
    const verText = info?.versionName ? `当前安装版本 v${esc(info.versionName)}。` : '暂时无法读取当前安装版本。';
    return `<details class="surface"><summary>客户端版本与自助更新</summary><p class="hint">${verText}</p><div class="actions"><button type="button" class="btn light" data-check-update>检查客户端更新</button></div></details>`;
}

function androidOriginBox() {
    if (!installedAndroid) return '';
    return `<details class="surface"><summary>切换校园站点地址</summary><form class="android-origin-form"><p>默认连接预设校园服务器。学校更换域名时可在此填入新的 HTTPS 地址。</p><label class="field"><span>站点 HTTPS 地址</span><input name="origin" type="url" placeholder="https://cats.school.edu.cn" value="${esc(location.origin)}"></label><div class="actions"><button type="submit" class="btn light">保存并重连</button><button type="button" class="btn ghost" data-origin-reset>恢复默认地址</button></div></form></details>`;
}

function bindAndroidOrigin(container) {
    if (!installedAndroid) return;
    container.querySelectorAll('[data-check-update]').forEach(btnEl => {
        btnEl.onclick = () => busy(btnEl, () => checkAppUpdate(true));
    });
    container.querySelectorAll('.android-origin-form').forEach(form => {
        form.onsubmit = e => {
            e.preventDefault();
            const val = form.elements.origin.value.trim().replace(/\/+$/, '');
            if (!window.prompt('campuscats-origin:set', val))
                notice('请输入合法的 HTTPS 站点根地址（不含路径和参数）。');
        };
        const reset = form.querySelector('[data-origin-reset]');
        if (reset) reset.onclick = () => window.prompt('campuscats-origin:reset', '');
    });
}
const navItems = [['home', '首页', 'home'], ['atlas', '图鉴', 'book'], ['capture', '拍照识猫', 'camera'], ['me', '我的', 'user']];
const sectionByPage = {
    map: 'home', community: 'home', surveys: 'home', lookup: 'home', guide: 'home',
    cat: 'atlas', journal: 'atlas', record: 'capture', 'device-capture': 'capture',
    device: 'me', album: 'me', encounter: 'me', review: 'me', 'agent-settings': 'me',
};
function chrome(page, requested = '') {
    const path = ['login', 'register', 'recover'].includes(page) ? requested || 'me' : requested || page;
    const current = path.split('/')[0];
    const active = path === 'atlas/favorites' ? 'me' : sectionByPage[current] || current;
    const capturePath = installedAndroid && !session ? 'device-capture' : 'capture';
    for (const id of ['primary', 'mobile']) {
        const nav = document.getElementById(id);
        if (!nav.childElementCount) {
            nav.innerHTML = navItems.map(([, text, symbol]) =>
                `<a>${id === 'mobile' ? icon(symbol) : ''}<span>${text}</span></a>`
            ).join('');
        }
        navItems.forEach(([key], index) => {
            const link = nav.children[index];
            link.href = '#' + (key === 'capture' ? capturePath : key);
            if (key === active) link.setAttribute('aria-current', 'page');
            else link.removeAttribute('aria-current');
        });
    }
    document.getElementById('account').innerHTML = icon('user') + esc(session?.nickname || '登录');
    document.getElementById('account').href = session ? '#me' : '#login/me';
}
function atlas(cats, mode) {
    const areas = [...new Set(cats.map(c => c.area).filter(Boolean))].sort();
    if (!areas.includes(filterArea))
        filterArea = '';
    main.innerHTML = head('猫猫图鉴', '按名字、别名、花色或状态，找找你见过的猫。') + `<div class="gallery-controls"><label class="search-box"><span class="screen-reader">搜索名字、别名、花色或性格</span>${icon('search')}<input type="search" id="query" maxlength="80" placeholder="搜索名字、别名、花色或性格"></label><select id="areas" aria-label="筛选区域"><option value="">全部区域</option>${areas.map(a => `<option value="${esc(a)}">${esc(a)}</option>`).join('')}</select><select id="tag-filter" aria-label="筛选状态"><option value="">全部状态</option><option value="neutered">已绝育</option><option value="intact">未绝育</option><option value="attention">需关注健康</option><option value="adopted">已领养毕业</option></select></div><div id="gallery-results" aria-live="polite"></div>`;
    if (mode === 'favorites') {
        main.insertAdjacentHTML('afterbegin', back('#me', '返回我的手记'));
        main.querySelector('h1').textContent = '我的收藏';
        main.querySelector('.page-head p').textContent = '从这里翻开你收藏的猫咪日记。';
    }
    const input = main.querySelector('#query'), select = main.querySelector('#areas'), tagSelect = main.querySelector('#tag-filter');
    input.value = lastFilter;
    select.value = filterArea;
    tagSelect.value = filterTag;
    function matchTag(cat) {
        if (!filterTag) return true;
        if (filterTag === 'neutered' || filterTag === 'intact') return cat.neutered === filterTag;
        return cat.care_status === filterTag;
    }
    function filter() {
        lastFilter = input.value;
        filterArea = select.value;
        filterTag = tagSelect.value;
        const q = lastFilter.trim().toLowerCase();
        const visible = cats.filter(cat => (!filterArea || cat.area === filterArea) && matchTag(cat) && (!q || catSearchText(cat).includes(q)));
        main.querySelector('#gallery-results').innerHTML = visible.length ? `<p class="meta">共 ${visible.length} 只</p><div class="gallery">${visible.map(cat => card(cat, 'journal')).join('')}</div>` : cats.length ? empty('search', '没有找到匹配的猫', '可以试试别名、其他花色，或清除筛选条件。', '<button id="filter-reset" class="btn light">清除筛选</button>') : mode === 'favorites' ? empty('book', '还没有收藏的猫咪', '打开一只猫的日记，就能收藏它。', btn('#atlas', '浏览图鉴', 'book')) : empty('book', '图鉴还在等第一只猫', '提交照片后，身份确认的猫会出现在这里。', btn('#capture', '记录一次目击', 'camera'));
        const reset = main.querySelector('#filter-reset');
        if (reset)
            reset.onclick = () => {
                input.value = '';
                select.value = '';
                tagSelect.value = '';
                filter();
            };
    }
    input.oninput = filter;
    select.onchange = filter;
    tagSelect.onchange = filter;
    filter();
    if (mode === 'search') input.focus({ preventScroll: true });
}
function entry(s) {
    const badge = s.identity_source === 'automatic' ? '<span class="pill confirmed">已自动归档</span>' : status(s.status);
    const estimate = s.identity_estimate?.choices?.length ? `<details><summary>提交时的身份概率估计</summary><ul>${
        s.identity_estimate.choices.map(({name, weight}) => `<li>${esc(name)} · ${(Number(weight) * 100).toLocaleString('zh-CN', {maximumFractionDigits: 2})}%</li>`).join('')
    }</ul></details>` : '';
    return `<article class="entry">${img('/media/thumb/' + Number(s.id) + '.jpg', '目击照片', 'loading="lazy"')}<div><h3>${s.cat_id ? `<a href="#cat/${Number(s.cat_id)}">${esc(s.cat_name || '已建档的猫')}</a>` : '目击记录 #' + Number(s.id)}</h3><p>${esc(s.area)} · ${esc(date(s.observed_at))}${typeof s.latitude === 'number' && typeof s.longitude === 'number' ? ` · 坐标 ${s.latitude.toFixed(4)}, ${s.longitude.toFixed(4)}` : ''}</p>${badge}${s.note ? `<p>${esc(s.note)}</p>` : ''}${estimate}</div>${s.frame_id ? `<a class="link" href="#encounter/${Number(s.frame_id)}">查看这次相遇</a>` : s.cat_id && s.status === 'confirmed' ? `<a class="link" href="#journal/${Number(s.cat_id)}/${Number(s.id)}">查看目击详情</a>` : ''}</article>`;
}
function catPage({ cat, sightings }, allCats = []) {
    const reviewer = session?.role === 'reviewer';
    const mergeTargets = allCats.filter(c => c.id !== cat.id);
    main.innerHTML = back('#atlas', '返回猫猫图鉴') + `<div class="profile">${img(cat.photo_url, cat.name, 'class="photo"')}<div class="sheet">${head(cat.name, `档案 #${cat.id} · ${cat.sightings} 次目击`)}${catTags(cat)}
 <p>${icon('pin')} ${esc(cat.area || '区域待补')} · 最近目击于${esc(date(cat.last_seen))}</p><p><strong>外观特征</strong>　${esc(cat.coat || '待补充')}</p>
 <p><strong>性别与绝育</strong>　${esc(SEX_LABELS[cat.sex] || '性别待确认')} · ${esc(NEUTERED_LABELS[cat.neutered] || '绝育待确认')} · ${esc(CARE_LABELS[cat.care_status] || '在校活跃')}</p>
 ${cat.temperament ? `<p><strong>相处提示</strong>　${esc(cat.temperament)}</p>` : ''}
 <p><strong>品种核验</strong>　${cat.breed_status === 'verified' ? esc(cat.breed) + '（已核验）' : '尚未确认'}</p>
 ${reviewer && cat.evidence ? `<p class="hint">核验记录 · ${esc(cat.evidence)}</p>` : ''}
 <p><strong>大家也叫它</strong>　${cat.aliases?.length ? cat.aliases.map(esc).join('、') : '暂无其他称呼'}</p>
 ${session ? `<details><summary>补充一个别名</summary><form id="alias"><label class="field"><span>你听过的称呼</span><input name="name" maxlength="40" required></label><p class="form-error"></p><button type="submit" class="btn light">提交别名审核</button></form></details>` : btn('#login/cat/' + cat.id, '登录后补充别名', '', 'light')}</div></div>
 ${reviewer ? `<details class="surface"><summary>编辑档案信息（花色 · 绝育 · 状态 · 性格）</summary><form id="cat-profile"><div class="form-grid"><label class="field"><span>档案名</span><input name="name" required maxlength="60" value="${esc(cat.name)}"></label><label class="field"><span>花色或毛长</span><input name="coat" maxlength="80" value="${esc(cat.coat || '')}"></label></div>
 <div class="form-grid"><label class="field"><span>性别</span><select name="sex">${Object.entries(SEX_LABELS).map(([k, v]) => `<option value="${k}" ${cat.sex === k ? 'selected' : ''}>${esc(v)}</option>`).join('')}</select></label>
 <label class="field"><span>绝育状态</span><select name="neutered">${Object.entries(NEUTERED_LABELS).map(([k, v]) => `<option value="${k}" ${cat.neutered === k ? 'selected' : ''}>${esc(v)}</option>`).join('')}</select></label>
 <label class="field"><span>在校状态</span><select name="care_status">${Object.entries(CARE_LABELS).map(([k, v]) => `<option value="${k}" ${cat.care_status === k ? 'selected' : ''}>${esc(v)}</option>`).join('')}</select></label></div>
 <label class="field"><span>性格与相处提示</span><input name="temperament" maxlength="120" value="${esc(cat.temperament || '')}" placeholder="例如，亲人可摸 / 怕生勿扰 / 护食勿碰"></label>
 <label class="field"><span>更新说明（选填）</span><input name="reason" maxlength="400" placeholder="例如，春季绝育回放登记"></label>
 <p class="form-error"></p><div class="actions"><button type="submit" class="btn">保存档案信息</button>${cat.cover_sighting_id ? `<button type="button" class="btn light" id="clear-cover">恢复默认最新照封面</button>` : ''}</div></form></details>
 <details class="surface"><summary>维护品种核验</summary><form id="breed"><p>请根据能对应到这只猫的可靠来源核实。普通外观相似时保留“尚未确认”。</p><label class="field"><span>核验品种（留空可撤销）</span><input name="breed" maxlength="80" value="${esc(cat.breed || '')}"></label><label class="field"><span>可复核的证据来源或撤销原因</span><textarea name="evidence" required maxlength="800" rows="2"></textarea></label><p class="form-error"></p><button type="submit" class="btn">保存核验</button></form></details>
 ${mergeTargets.length ? `<details class="surface"><summary>合并重复档案</summary><form id="merge-cat"><p>若确认当前档案「${esc(cat.name)}」与另一份已有档案其实是同一只猫，可将其目击记录与别名合并过去。原档案名会自动保留为别名。</p><label class="field"><span>并入目标档案</span><select name="target_id" required><option value="">选择保留的目标档案</option>${mergeTargets.map(t => `<option value="${Number(t.id)}">${esc(t.name)} (#${Number(t.id)} · ${esc(t.coat || '花色待补')})</option>`).join('')}</select></label><label class="field"><span>合并依据</span><textarea name="reason" required maxlength="800" rows="2" placeholder="写明判断为同一只猫的花纹或线下核实依据"></textarea></label><p class="form-error"></p><button type="submit" class="btn light">确认合并档案</button></form></details>` : ''}` : ''}
 <div class="section-head"><h2>目击时间线</h2></div><div class="stack">${sightings.map(s => entry(s) + (reviewer ? `<details class="sheet"><summary>维护目击 #${s.id}${cat.cover_sighting_id === s.id ? '（当前精选封面）' : ''}</summary><div class="actions" style="margin-bottom:10px">${cat.cover_sighting_id === s.id ? '<span class="pill confirmed">当前档案封面</span>' : `<button type="button" class="btn light" data-pin-cover="${s.id}">设为档案封面</button>`}</div><form data-reopen="${s.id}"><label class="field"><span>重审退回原因</span><input name="reason" required maxlength="400"></label><p class="form-error"></p><button type="submit" class="btn light">退回待辨认</button></form></details>` : '')).join('')}</div>`;
    const alias = main.querySelector('#alias');
    if (alias)
        alias.onsubmit = e => {
            e.preventDefault();
            busy(alias.querySelector('button'), async () => {
                await api(`/cats/${cat.id}/aliases`, formValues(alias));
                alias.reset();
                notice('别名已提交，审核通过后会出现在档案里。');
            });
        };
    const profileForm = main.querySelector('#cat-profile');
    if (profileForm) {
        profileForm.onsubmit = e => {
            e.preventDefault();
            busy(profileForm.querySelector('[type=submit]'), async () => {
                await api(`/cats/${cat.id}/profile`, formValues(profileForm));
                notice('档案信息已更新。');
                await route();
            }, profileForm);
        };
        const clearCover = main.querySelector('#clear-cover');
        if (clearCover) {
            clearCover.onclick = () => busy(clearCover, async () => {
                await api(`/cats/${cat.id}/profile`, { cover_sighting_id: null, reason: '恢复默认封面' });
                notice('已恢复默认最新照封面。');
                await route();
            });
        }
    }
    const mergeForm = main.querySelector('#merge-cat');
    if (mergeForm) {
        mergeForm.onsubmit = e => {
            e.preventDefault();
            busy(mergeForm.querySelector('[type=submit]'), async () => {
                const v = formValues(mergeForm);
                const res = await api(`/cats/${cat.id}/merge`, { target_id: Number(v.target_id), reason: v.reason.trim() });
                notice('档案已合并。');
                location.hash = 'cat/' + res.target_id;
            }, mergeForm);
        };
    }
    main.querySelectorAll('[data-pin-cover]').forEach(b => b.onclick = () => busy(b, async () => {
        await api(`/cats/${cat.id}/profile`, { cover_sighting_id: Number(b.dataset.pinCover), reason: '设置精选封面照' });
        notice('已设为档案封面照。');
        await route();
    }));
    const breed = main.querySelector('#breed');
    if (breed)
        bindBreed(breed, cat, route);
    main.querySelectorAll('[data-reopen]').forEach(form => form.onsubmit = e => {
        e.preventDefault();
        busy(form.querySelector('button'), async () => {
            await api(`/review/${form.dataset.reopen}`, { action: 'reopen', reason: form.elements.reason.value });
            notice('已退回待辨认。');
            location.hash = 'review';
        });
    });
}
function auth(mode, requested = 'me') {
    const target = /^(home|atlas(?:\/favorites)?|map|agent-settings|capture(?:\/\d{1,16})?|record\/\d{1,18}|journal\/\d{1,18}(?:\/\d{1,18})?|community(?:\/\d{1,5})?|me|review|album|surveys|cat\/\d{1,18}|encounter\/\d{1,18}(?:\/\d{1,18})?|profile\/[a-f0-9]{32})$/.test(requested) ? requested : 'me';
    const create = mode === 'register', recover = mode === 'recover';
    const title = recover ? '找回密码' : create ? '创建观察账号' : '登录琴园有猫';
    const [page, id] = target.split('/');
    const backLinks = {
        record: ['#journal/' + id, '返回猫咪日记'],
        journal: ['#' + target, '返回猫咪日记'],
        cat: ['#' + target, '返回猫咪档案'],
        community: ['#' + target, '返回待辨认'],
    };
    const personal = page === 'me' || target === 'atlas/favorites' || sectionByPage[page] === 'me';
    const entry = personal ? ['#me', '返回我的手记'] : ['#home', '返回首页'];
    if (page === 'capture' && id && installedAndroid) backLinks.capture = ['#device', '返回本机草稿'];
    const backLink = back(...(recover ? ['#login/' + target, '返回登录'] : backLinks[page] || entry));
    chrome(mode, target);
    main.innerHTML = `<div class="tiny">${backLink}${head(title, create ? '注册后可以提交目击，收集自己的重遇卡片。' : '')}<form class="surface" id="auth">${recover ? '' : `<div class="seg"><a class="${!create ? 'active' : ''}" href="#login/${target}">登录</a><a class="${create ? 'active' : ''}" href="#register/${target}">注册</a></div>`}
 <label class="field"><span>邮箱</span><input name="email" required type="email" autocomplete="email" maxlength="254"></label>
 ${create ? '<div class="account-code"><label class="field"><span>邮箱验证码</span><input name="verification_code" required inputmode="numeric" pattern="[0-9]{6}" maxlength="6" autocomplete="one-time-code"></label><button class="btn light" type="button" id="send-register-code">发送验证码</button></div><p class="hint" id="register-code-status" aria-live="polite"></p><label class="field"><span>昵称</span><input name="nickname" required maxlength="32" autocomplete="nickname"></label>' : ''}
 ${recover ? '<label class="field"><span>账号恢复码</span><input name="recovery_code" required autocomplete="off"></label>' : ''}
 <label class="field"><span>${recover ? '新密码' : '密码'}</span><input name="password" required ${mode === 'login' ? '' : 'minlength="8"'} type="password" autocomplete="${mode === 'login' ? 'current-password' : 'new-password'}" maxlength="128">${mode === 'login' ? '' : '<small>至少 8 个字符。</small>'}</label><p class="form-error" role="alert"></p><div class="actions"><button type="submit" class="btn">${recover ? '重设密码' : create ? '注册并登录' : '登录'}</button>${mode === 'login' ? `<a class="link" href="#recover/${target}">忘记密码</a>` : ''}</div></form></div>`;
    const form = main.querySelector('form');
    if (create) {
        const control = form.querySelector('#send-register-code');
        const note = form.querySelector('#register-code-status');
        const email = form.elements.email;
        let timer, deadline = 0, sending = false;
        function updateSend() {
            const seconds = Math.max(0, Math.ceil((deadline - Date.now()) / 1000));
            control.disabled = sending || seconds > 0;
            control.textContent = seconds ? `重新发送（${seconds} 秒）` : '发送验证码';
            if (seconds === 0) clearInterval(timer);
        }
        control.onclick = async () => {
            if (!email.reportValidity() || sending || deadline > Date.now()) return;
            const address = email.value.trim();
            form.querySelector('.form-error').textContent = '';
            sending = true;
            updateSend();
            try {
                await api('/register/code', { email: address });
                if (!form.isConnected) return;
                deadline = Date.now() + 60_000;
                note.textContent = '已受理。请查收验证码，也可以检查垃圾邮件。';
                clearInterval(timer);
                timer = setInterval(updateSend, 250);
                if (email.value.trim() === address) form.elements.verification_code.focus();
            } catch (error) {
                note.textContent = error.message;
            } finally {
                sending = false;
                updateSend();
            }
        };
        email.addEventListener('input', () => { form.elements.verification_code.value = ''; });
        clean = () => clearInterval(timer);
    }
    form.onsubmit = e => {
        e.preventDefault();
        busy(form.querySelector('[type=submit]'), async () => {
            const reply = await api('/' + mode, formValues(form));
            resetAgent();
            session = reply.user;
            recoveryCode = reply.recovery_code || '';
            chrome(mode, target);
            if (recoveryCode) {
                clean?.();
                main.innerHTML = `<div class="tiny">${head('保存账号恢复码', '忘记密码时，可以用邮箱和恢复码重设密码。')}<section class="surface"><code style="user-select:all;overflow-wrap:anywhere">${esc(recoveryCode)}</code><p>请把这串字符保存到私人密码管理器。这一页关闭后将无法再次查看。</p>${btn('#' + target, '已保存，继续', 'arrow')}</section></div>`;
                recoveryCode = '';
            }
            else {
                notice('已登录。');
                if (location.hash === '#' + target)
                    await route();
                else
                    location.replace('#' + target);
            }
        });
    };
}
async function saveReunion(r, element) {
    const fonts = '"Microsoft YaHei","PingFang SC",sans-serif';
    const get = async (url) => {
        const image = new Image();
        image.src = url;
        await image.decode();
        return image;
    };
    const photos = await Promise.all([get(r.first_photo_url), get(r.last_photo_url)]);
    const canvas = document.createElement('canvas');
    const dpr = 2;
    canvas.width = 1000 * dpr;
    canvas.height = 800 * dpr;
    const c = canvas.getContext('2d');
    c.scale(dpr, dpr);
    c.fillStyle = '#f1f1df';
    c.fillRect(0, 0, 1000, 800);
    c.fillStyle = '#163f37';
    c.font = 'bold 46px ' + fonts;
    c.fillText(fitText(c, r.cat_name + '的重遇卡片', 780), 35, 74);
    c.font = '26px ' + fonts;
    c.fillText('相隔 ' + r.days + ' 天', 38, 125);
    photos.forEach((p, i) => {
        const x = 35 + i * 475, y = 160, w = 455, h = 445;
        c.fillStyle = '#dde0cd';
        c.fillRect(x, y, w, h);
        const scale = Math.min(w / p.naturalWidth, h / p.naturalHeight);
        const dw = p.naturalWidth * scale, dh = p.naturalHeight * scale;
        c.drawImage(p, x + (w - dw) / 2, y + (h - dh) / 2, dw, dh);
        c.fillStyle = '#163f37';
        c.font = '23px ' + fonts;
        c.fillText(fitText(c, (i ? '最近目击' : '初次目击') + ' · ' + date(i ? r.last_at : r.first_at), w), x, 645);
    });
    const catUrl = `${location.origin}/#cat/${Number(r.cat_id)}`;
    if (drawQr(c, catUrl, 855, 665, 110, '#163f37', '#ffffff')) {
        c.fillStyle = '#526a60';
        c.font = '16px ' + fonts;
        c.fillText('扫码查看校园档案', 715, 755);
    }
    c.fillStyle = '#526a60';
    c.font = '21px ' + fonts;
    c.fillText('琴园有猫 · 校园猫图鉴', 35, 755);
    const url = canvas.toDataURL('image/png');
    element.innerHTML = img(url, '可长按保存的重遇卡片', 'style="width:100%;height:auto;aspect-ratio:auto"') +
        `<div class="actions" style="margin-top:8px"><a class="link" href="${url}" download="琴园有猫-重遇卡-${Number(r.cat_id)}.png">下载重遇卡</a><span class="hint">也可长按或右键保存卡片。</span></div>`;
}
function me(data) {
    const { user, sightings, reunions } = data;
    const inbox = Number(data.community_inbox) || 0;
    const messages = data.community_notifications || [];
    main.innerHTML = `<div class="narrow">${back('#home', '返回首页')}${ownProfile(data)}
 <a class="album-shortcut" href="#album">${icon('book')}<div><strong>我的猫册</strong><small>按校园区域翻看你遇见的猫</small></div>${icon('arrow')}</a>
 <div class="actions">${btn('#atlas/favorites', '我的收藏', 'bookmark', 'light')}${installedAndroid ? btn('#device', '本机草稿', 'image', 'light') : ''}</div>
 ${inbox || messages.length ? `<section class="surface"><h2>站内消息</h2>
     ${inbox ? `<div class="actions">${btn('#community', `参与辨认和命名（${inbox} 项）`, 'chat', 'light')}</div>` : ''}
     ${messages.map(message => `<article class="sheet"><strong>${esc(message.title)}</strong><p>${esc(message.message)}</p><small>目击 #${Number(message.sighting_id)} · ${esc(date(message.created))}</small></article>`).join('')}
 </section>` : ''}
 <div class="section-head"><h2>重遇卡片</h2></div>${reunions.length ? reunions.map((r, i) => `<article class="recap"><h2>${esc(r.cat_name)} <span>相隔 ${Number(r.days)} 天</span></h2><div class="compare">${[[r.first_photo_url, r.first_at, '初次目击'], [r.last_photo_url, r.last_at, '最近目击']].map(([url, when, title]) => `<figure>${img(url, title, 'loading="lazy"')}<figcaption>${title} · ${esc(date(when))}</figcaption></figure>`).join('')}</div><button type="button" class="btn light" data-export="${i}">生成可保存卡片</button><div class="export-result"></div></article>`).join('') : empty('time', '下一次相遇，会留下对照', '再次记录同一只猫并确认身份后，就能在这里看到两次目击的照片。')}
 <div class="section-head"><h2>最近目击</h2><span>${sightings.length} 条</span></div><div class="stack">${sightings.length ? sightings.slice(0, 3).map(entry).join('') : empty('camera', '还没有目击记录', '在校园偶遇一只猫时，拍下一张照片。', btn('#capture', '记录目击', 'camera'))}</div>
 ${sightings.length > 3 ? `<details class="surface"><summary>更早的目击</summary><div class="stack">${sightings.slice(3).map(entry).join('')}</div></details>` : ''}
 ${user.role === 'reviewer' ? btn('#review', '进入维护工作台', 'review', 'light') : ''}
 ${androidUpdateBox()}
 ${androidOriginBox()}
 <details class="surface"><summary>猫猫助手与模型设置</summary><p class="hint">可在此配置你的个人 AI 接口${user.role === 'reviewer' ? '或全校共用的模型服务' : ''}，未设置时默认使用校园图鉴助手。</p><div class="actions">${btn('#agent-settings', '配置 AI 助手接口', 'focus', 'light')}</div></details>
 <details class="surface"><summary>账号管理</summary><p>${esc(user.email)}</p><button class="btn light" id="logout">退出登录</button><form id="delete-account"><p>注销后将撤回你的目击、照片及由此产生的公开记录。请确认需要注销，再输入当前密码。</p><label class="field"><span>当前密码</span><input name="password" type="password" required autocomplete="current-password"></label><p class="form-error"></p><button class="btn light" type="submit">确认注销账号</button></form></details></div>`;
    clean = bindProfile(main, route);
    bindAndroidOrigin(main);
    const out = main.querySelector('#logout');
    out.onclick = () => busy(out, async () => {
        await api('/logout', {});
        resetAgent();
        session = null;
        location.hash = 'home';
        notice('已退出登录。');
    });
    main.querySelectorAll('[data-export]').forEach(b => b.onclick = () => busy(b, () => saveReunion(reunions[Number(b.dataset.export)], b.nextElementSibling)));
    const del = main.querySelector('#delete-account');
    del.onsubmit = e => {
        e.preventDefault();
        busy(del.querySelector('button'), async () => {
            await api('/account/delete', formValues(del));
            resetAgent();
            session = null;
            location.hash = 'home';
            notice('账号已注销。');
        });
    };
}
function guestMe() {
    main.innerHTML = `<div class="narrow">${back('#home', '返回首页')}${head('我的手记')}
        <section class="surface"><div class="actions">${btn('#login/me', '登录', 'user')}${btn('#register/me', '注册', '', 'light')}</div></section>
        ${installedAndroid ? btn('#device', '本机草稿', 'image', 'light') : ''}
        ${androidUpdateBox()}${androidOriginBox()}</div>`;
    bindAndroidOrigin(main);
}
function guide() {
    main.innerHTML = `<div class="narrow">${back('#home', '返回首页')}${head('拍摄指南', '用看得清的照片，让下一位观察者有据可查。')}<section class="surface"><div class="guide-row"><h3>让猫留在原处</h3><p>保持距离，等它自然转身。用环境光拍下脸部、四肢或侧身。</p></div><div class="guide-row"><h3>给辨认留下线索</h3><p>尽量拍清鼻纹、足部白斑和尾部花色。如果猫在照片中太小，靠近裁切框比放大模糊图更有帮助。</p></div><div class="guide-row"><h3>同框时，逐只标记</h3><p>在照片上沿每只猫的身体画框，再逐一与已有档案比较。区域和时间可作为辅助线索。</p></div><div class="guide-row"><h3>分开记录花色和品种</h3><p>外观可以描述为“橘白短毛”。能对应到这只猫的可靠来源经维护者核对后，档案才会显示已核验的品种。</p></div></section></div>`;
}
function showFeed(data, overview = null, retry = null) {
    feedPage(main, data, {
        overview, retry,
        openAgent: () => document.querySelector('#agent-fab').click(),
    });
    if (retry && installedAndroid) {
        main.querySelector('.journal-layout').insertAdjacentHTML('beforeend', androidOriginBox());
        bindAndroidOrigin(main);
    }
}

async function loadFeed(overview) {
    try {
        return await api('/journal');
    } catch (error) {
        if (error.status !== 404) throw error;
        const { cats } = await (overview || api('/home'));
        const profiles = await Promise.allSettled(cats.slice(0, 4).map(cat => api('/cats/' + cat.id)));
        const recent = profiles.flatMap(result => result.status === 'fulfilled'
            ? result.value.sightings.filter(s => s.status === 'confirmed') : []);
        recent.sort((a, b) => b.observed_at.localeCompare(a.observed_at) || b.id - a.id);
        return { recent: recent.slice(0, 16) };
    }
}

function focusRouteContent() {
    if (!main.contains(document.activeElement)) main.focus({ preventScroll: true });
}

function clearJournalTransition() {
    document.documentElement.classList.remove('journal-transition');
    main.style.viewTransitionName = '';
    main.querySelectorAll('[data-journal-photo]').forEach(photo => { photo.style.viewTransitionName = ''; });
}

function paintJournal(version, page, shared, render, focusAfterRoute) {
    const previous = main.dataset.page;
    const betweenFeedAndDiary = (previous === 'home' && page === 'journal') || (previous === 'journal' && page === 'home');
    const photoSelector = '[data-journal-photo="' + shared + '"]';
    const source = previous === 'home' && lastFeedPhoto?.isConnected && lastFeedPhoto.matches(photoSelector)
        ? lastFeedPhoto : main.querySelector(photoSelector);
    const motion = !matchMedia('(prefers-reduced-motion: reduce)').matches;
    const animate = betweenFeedAndDiary && motion && typeof document.startViewTransition === 'function';
    const draw = () => {
        if (version !== serial) return;
        main.dataset.page = page;
        render();
        if (page === 'home') {
            window.scrollTo(0, previous === 'journal' ? feedScroll : 0);
        } else {
            window.scrollTo(0, 0);
            main.querySelector('.selected-entry:not(:first-child)')?.scrollIntoView({ block: 'start' });
        }
        if (focusAfterRoute) focusRouteContent();
        if (animate && source) {
            const target = main.querySelector(photoSelector);
            if (target) target.style.viewTransitionName = 'journal-photo';
        } else if (motion) {
            main.querySelector('.journal-layout').animate([{ opacity: .65 }, { opacity: 1 }], { duration: 165 });
        }
    };
    if (!animate) {
        draw();
        return;
    }
    document.documentElement.classList.add('journal-transition');
    main.style.viewTransitionName = 'journal-page';
    if (source) source.style.viewTransitionName = 'journal-photo';
    const transition = document.startViewTransition(draw);
    journalTransition = transition;
    const finish = () => {
        if (journalTransition !== transition) return;
        journalTransition = null;
        clearJournalTransition();
    };
    transition.finished.then(finish, finish);
}

async function route({ focusAfterRoute = false } = {}) {
    const version = ++serial;
    if (journalTransition) {
        journalTransition.skipTransition();
        journalTransition = null;
        clearJournalTransition();
    }
    if (clean) {
        clean();
        clean = null;
    }
    const parts = location.hash.slice(1).split('/');
    let [page, id] = parts;
    if (!page || page === 'content')
        page = 'home';
    if (main.dataset.page === 'home' && page !== 'home') feedScroll = window.scrollY;
    const staged = ['home', 'journal'].includes(page) && Boolean(main.querySelector('.journal-layout'));
    if (!staged) {
        main.dataset.page = page;
        main.innerHTML = '<p class="loading">正在读取…</p>';
        window.scrollTo(0, 0);
    }
    const requested = parts.join('/');
    chrome(page, requested);
    const localLinks = btn('#device', '本机草稿', 'book', 'light') + btn('#guide', '拍摄指南', 'focus', 'light');
    try {
        if (page === 'guide') { guide(); return; }
        if (page === 'map') { clean = campusMapPage(main); return; }
        if (page === 'lookup') {
            clean = capturePage(main, null, {lookupOnly:true});
            return;
        }
        if (installedAndroid && (page === 'device' || page === 'device-capture')) {
            const device = await import('./device.js');
            if (version !== serial) return;
            if (page === 'device') await device.devicePage(main, () => version === serial);
            else clean = capturePage(main, () => { location.hash = 'device'; }, {saveLocal:device.saveNote});
            return;
        }
        if (page === 'home' && !staged) showFeed(null);
        const personal = await api(page === 'me' ? '/me' : '/session');
        if (version !== serial)
            return;
        if (session?.id !== personal.user?.id) resetAgent();
        session = personal.user;
        chrome(page, requested);
        if (['login', 'register', 'recover'].includes(page)) {
            auth(page, parts.slice(1).join('/') || 'me');
            return;
        }
        if (page === 'community' && !session) {
            main.innerHTML = `<div class="journal-layout">${back('#home', '返回首页')}${head('待辨认', '看看同学拍到了谁，帮忙认猫或给新猫取名。')}${btn('#login/community', '登录后参与', 'user')}</div>`;
            return;
        }
        if ((['capture', 'record', 'review', 'album', 'encounter', 'agent-settings'].includes(page) || (page === 'atlas' && id === 'favorites')) && !session) {
            auth('login', requested);
            return;
        }
        if (page === 'me') {
            if (session) me(personal);
            else guestMe();
            return;
        }
        if (page === 'profile') {
            if (!validProfileToken(id) || parts.length !== 2) {
                unavailableProfile(main);
            } else if (!session) {
                auth('login', requested);
            } else {
                try {
                    const profile = await api('/profiles/' + id);
                    if (version === serial) sharedProfile(main, profile);
                } catch (error) {
                    if (error.status !== 404) throw error;
                    if (version === serial) unavailableProfile(main);
                }
            }
            return;
        }
        if (page === 'community') {
            const number = /^\d{1,5}$/.test(id || '') ? Number(id) : 0;
            const board = await api(number ? '/community/page/' + number : '/community');
            if (version === serial) communityPage(main, board, number, () => version === serial && route());
            return;
        }
        if (page === 'agent-settings') {
            const settings = await api('/agent/settings');
            if (version === serial) agentSettings(main, settings, resetAgent);
            return;
        }
        if (page === 'surveys') {
            const data = await api('/surveys');
            if (version === serial) clean = surveyPage(main, data, session, route);
            return;
        }
        if (page === 'album') {
            const data = await api('/me/album');
            if (version === serial) albumPage(main, data);
            return;
        }
        if (page === 'encounter' && /^\d{1,18}$/.test(id)) {
            const data = await api('/me/frames/' + id);
            if (version === serial) clean = encounterPage(main, data, parts[2]);
            return;
        }
        if (page === 'capture' || page === 'record') {
            let draft = null, device = null, reference = null;
            if (page === 'record') {
                if (!/^\d{1,18}$/.test(id || '')) throw new Error('该猫咪档案不可用。');
                reference = (await api('/cats/' + id)).cat;
                if (version !== serial) return;
            } else if (installedAndroid && id) {
                device = await import('./device.js');
                draft = await device.getNote(id);
                if (version !== serial) return;
                if (!draft) throw new Error('本机未找到这份草稿。');
            }
            clean = capturePage(main, reply => {
                if (draft) device.removeNote(draft.id).catch(() => notice('已上传，可在本机草稿中删除原稿。'));
                const newCat = reply.community?.some(topic => topic.state === 'private_name');
                const poll = reply.community?.some(topic => topic.state === 'poll');
                if (newCat || poll) {
                    const actions = [newCat && '发现了新猫。你拥有命名权。', poll && '待辨认的目击已发起 24 小时投票。'];
                    notice(actions.filter(Boolean).join(''));
                    location.hash = 'community';
                } else {
                    location.hash = 'encounter/' + reply.sightings[0].frame_id;
                }
            }, {draft, reference});
            return;
        }
        if (page === 'journal' && /^\d{1,18}$/.test(id || '')) {
            const data = await api('/cats/' + id);
            if (version !== serial) return;
            diarySelection = /^\d{1,18}$/.test(parts[2] || '') ? Number(parts[2]) : 0;
            paintJournal(version, 'journal', diarySelection, () => {
                clean = diaryPage(main, data, session, diarySelection);
            }, focusAfterRoute);
            return;
        }
        if (page === 'review') {
            if (session?.role !== 'reviewer') {
                main.innerHTML = empty('review', '此页面需维护者权限', '可以返回首页浏览已建档的校园猫。', btn('#home', '返回首页'));
                return;
            }
            const [r, h] = await Promise.all([api('/review'), api('/home')]);
            if (version === serial)
                reviewPage(main, r, h.cats, route);
            return;
        }
        if (page === 'cat' && /^\d+$/.test(id)) {
            const [d, homeData] = await Promise.all([
                api('/cats/' + id),
                session?.role === 'reviewer' ? api('/home').catch(() => ({ cats: [] })) : Promise.resolve({ cats: [] }),
            ]);
            if (version === serial)
                catPage(d, homeData.cats || []);
            return;
        }
        if (page !== 'atlas') {
            const overviewRequest = api('/home');
            const [overview, feed] = await Promise.allSettled([overviewRequest, loadFeed(overviewRequest)]);
            if (version !== serial) return;
            const retry = overview.status === 'rejected' || feed.status === 'rejected' ? route : null;
            paintJournal(version, 'home', diarySelection, () => showFeed(feed.value, overview.value, retry), focusAfterRoute);
            return;
        }
        const [result, favorites] = await Promise.all([
            api('/home'), page === 'atlas' && id === 'favorites' ? loadFeed() : null,
        ]);
        if (version !== serial)
            return;
        atlas(favorites ? result.cats.filter(cat => favorites.favorite_ids?.includes(cat.id)) : result.cats, id);
    }
    catch (e) {
        if (version === serial) {
            main.dataset.page = page;
            if (page === 'home') { showFeed(null, null, route); return; }
            if (installedAndroid && page === 'me') { guestMe(); return; }
            main.innerHTML = empty('focus', '暂时无法读取', e.message, '<div class="actions"><button class="btn light" id="retry">重新读取</button>' + (installedAndroid ? localLinks : '') + '</div>') + androidOriginBox();
            main.querySelector('#retry').onclick = route;
            bindAndroidOrigin(main);
        }
    }
    finally {
        if (focusAfterRoute && version === serial && !journalTransition) focusRouteContent();
    }
}
document.querySelector('.skip').addEventListener('click', event => {
    event.preventDefault();
    main.focus();
});
window.addEventListener('hashchange', () => route({ focusAfterRoute: true }));
for (const id of ['primary', 'mobile']) {
    document.getElementById(id).addEventListener('click', event => {
        if (event.target.closest('a[href="#home"]') && main.dataset.page === 'home') {
            window.scrollTo(0, 0);
        }
    });
}
window.addEventListener('pagehide', () => {
    if (clean)
        clean();
});
window.addEventListener('pageshow', e => {
    if (e.persisted)
        route();
});
if (!installedAndroid && 'serviceWorker' in navigator && isSecureContext)
    navigator.serviceWorker.register('/sw.js').catch(() => { });
const resetAgent = initAgentWidget();
route();
if (installedAndroid) checkAppUpdate(false);
