import { api, back, busy, esc, head, icon, notice } from './ui.js';

const tokenPattern = /^[a-f0-9]{32}$/;
const presetPattern = /^avatar-(?:0[1-9]|1[0-8])$/;
const presetGroups = [
    ['猫咪', ['猫脸', '露齿笑', '笑出眼泪', '开心', '爱心眼', '得意']],
    ['自然', ['草叶', '风中树叶', '向日葵', '月亮', '蘑菇', '彩虹']],
    ['图形', ['绿色圆形', '黄色圆形', '紫色圆形', '蓝色菱形', '橙色菱形', '闪光']],
];
export function validProfileToken(value) {
    return tokenPattern.test(value || '');
}
function avatarMarkup(profile, own) {
    const { avatar_url: url, avatar_preset: preset } = profile || {};
    const cleanUrl = typeof url === 'string' && (own
        ? /^\/api\/me\/avatar(?:\?v=[\w-]+)?$/.test(url)
        : /^\/api\/profiles\/[a-f0-9]{32}\/avatar(?:\?v=[\w-]+)?$/.test(url)) ? url : '';
    const src = cleanUrl || (presetPattern.test(preset || '') ? '/assets/avatars/' + preset + '.png' : '');
    return '<div class="account-avatar">' + (src ? `<img src="${esc(src)}" alt="头像" width="80" height="80">` : icon('user')) + '</div>';
}
function earnedBadges(badges) {
    return badges.length ? `<ul class="account-earnings">${badges.map(b => `<li title="${esc(b.description)}">${icon(b.icon)}${esc(b.title)}</li>`).join('')}</ul>` : '';
}
function badgeWall(catalog) {
    return `<ul class="account-badges">${catalog.map(b => `<li class="${b.unlocked ? 'earned' : 'locked'}"><span class="badge-mark">${icon(b.icon)}</span><div><strong>${esc(b.title)}</strong><span>${b.unlocked ? '已点亮 · ' + Number(b.count) + ' 次' : '未点亮'}</span><p>${esc(b.description)}</p></div></li>`).join('')}</ul>`;
}
function profileHeading(nickname, profile, badges, own) {
    return `<div class="account-heading">${avatarMarkup(profile, own)}<div><h1>${esc(nickname)}</h1>${profile?.bio ? `<p>${esc(profile.bio)}</p>` : ''}${earnedBadges(badges)}</div></div>`;
}
export function ownProfile(data) {
    const { user, profile } = data;
    const badges = data.badges || [];
    const catalog = data.badge_catalog || badges.map(b => ({ ...b, unlocked: true }));
    const token = validProfileToken(profile?.share_token) ? profile.share_token : '';
    let number = 0;
    const presets = presetGroups.map(([group, labels]) => `<fieldset class="account-presets"><legend>${group}</legend><div>${labels.map(label => {
        const id = 'avatar-' + String(++number).padStart(2, '0');
        return `<button type="button" class="account-preset" data-avatar="${id}" title="${label}" aria-label="${label}" aria-pressed="${profile?.avatar_preset === id}"><img width="44" height="44" src="/assets/avatars/${id}.png" alt=""></button>`;
    }).join('')}</div></fieldset>`).join('');
    return `<section class="account-profile" aria-label="个人主页">
        ${profileHeading(user.nickname, profile, badges, true)}
        <dl class="account-stats"><div><dt>目击</dt><dd>${data.sightings.length}</dd></div><div><dt>重遇</dt><dd>${data.reunions.length}</dd></div><div><dt>已点亮徽章</dt><dd>${badges.length} / ${catalog.length}</dd></div></dl>
        <details class="account-edit">
            <summary>编辑个人主页</summary>
            <form id="account-profile-edit">
                <label class="field"><span>个人简介</span><textarea name="bio" rows="2" maxlength="80">${esc(profile?.bio || '')}</textarea></label>
                <label class="account-switch"><input type="checkbox" name="share" ${token ? 'checked' : ''}>允许登录用户通过链接查看主页</label>
                <p class="form-error" role="alert"></p>
                <div class="actions"><button type="submit" class="btn">保存资料</button>${token ? `<button type="button" id="account-copy" class="btn light" data-token="${token}">复制分享链接</button>` : ''}</div>
                ${token ? `<label class="field"><span>主页地址</span><input id="account-share-url" readonly></label><a class="link" href="#profile/${token}">预览分享页</a>` : ''}
            </form>
            <form id="account-avatar-edit">
                <h2>更换头像</h2>
                <label class="field"><span>选择图片</span><input type="file" name="photo" accept="image/*"></label>
                <div class="account-crop" hidden>
                    <canvas width="256" height="256" aria-label="头像预览"></canvas>
                    <div><label class="field">缩放<input name="zoom" type="range" min="1" max="3" step="0.05" value="1"></label>
                    <label class="field">横向位置<input name="x" type="range" min="0" max="100" value="50"></label>
                    <label class="field">纵向位置<input name="y" type="range" min="0" max="100" value="50"></label>
                    <button class="btn" type="submit">保存所选图片</button></div>
                </div>
                ${presets}
                <p class="form-error" role="alert"></p>
                <button type="button" class="btn light" id="account-avatar-default">恢复默认头像</button>
            </form>
        </details>
    </section>
    <section class="account-wall"><h2>我的徽章</h2>${badgeWall(catalog)}</section>`;
}
export function bindProfile(main, refresh) {
    const profile = main.querySelector('#account-profile-edit');
    const share = profile.querySelector('#account-share-url');
    if (share) {
        const copy = profile.querySelector('#account-copy');
        share.value = new URL('/#profile/' + copy.dataset.token, location.origin).href;
        copy.onclick = async () => {
            try {
                await navigator.clipboard.writeText(share.value);
                notice('已复制分享链接。');
            } catch {
                share.focus();
                share.select();
            }
        };
    }
    profile.onsubmit = event => {
        event.preventDefault();
        busy(profile.querySelector('[type=submit]'), async () => {
            await api('/me/profile', { bio: profile.elements.bio.value.trim(), share: profile.elements.share.checked });
            notice('个人主页已保存。');
            await refresh();
        });
    };

    const avatar = main.querySelector('#account-avatar-edit');
    const crop = avatar.querySelector('.account-crop');
    const canvas = crop.querySelector('canvas');
    const context = canvas.getContext('2d');
    let bitmap = null, loadNumber = 0;
    function paint() {
        const length = Math.min(bitmap.width, bitmap.height) / Number(avatar.elements.zoom.value);
        const x = (bitmap.width - length) * Number(avatar.elements.x.value) / 100;
        const y = (bitmap.height - length) * Number(avatar.elements.y.value) / 100;
        context.fillStyle = '#ffffff';
        context.fillRect(0, 0, 256, 256);
        context.drawImage(bitmap, x, y, length, length, 0, 0, 256, 256);
    }
    avatar.elements.photo.onchange = async () => {
        const loading = ++loadNumber;
        bitmap?.close();
        bitmap = null;
        crop.hidden = true;
        const file = avatar.elements.photo.files[0];
        const error = avatar.querySelector('.form-error');
        error.textContent = '';
        if (!file) return;
        try {
            if (file.size > 12 * 1024 * 1024) throw new Error('请选择不超过 12 MB 的图片。');
            const decoded = await createImageBitmap(file);
            if (loading !== loadNumber || !avatar.isConnected) {
                decoded.close();
                return;
            }
            bitmap = decoded;
            avatar.elements.zoom.value = 1;
            avatar.elements.x.value = avatar.elements.y.value = 50;
            paint();
            crop.hidden = false;
        } catch (failure) {
            if (loading === loadNumber) error.textContent = failure.message || '无法读取这张图片。';
        }
    };
    crop.querySelectorAll('input').forEach(input => input.oninput = () => { if (bitmap) paint(); });
    let saving = false;
    const saveAvatar = (button, body) => busy(button, async () => {
        if (saving) return;
        saving = true;
        try {
            await api('/me/avatar', body);
            notice('头像已更新。');
            await refresh();
        } finally {
            saving = false;
        }
    }, avatar);
    avatar.onsubmit = event => {
        event.preventDefault();
        if (bitmap) saveAvatar(avatar.querySelector('[type=submit]'), { image: canvas.toDataURL('image/jpeg', 0.9) });
    };
    avatar.querySelectorAll('[data-avatar]').forEach(button => button.onclick = () => saveAvatar(button, { preset: button.dataset.avatar }));
    const defaultButton = avatar.querySelector('#account-avatar-default');
    defaultButton.onclick = () => saveAvatar(defaultButton, { remove: true });
    return () => {
        loadNumber++;
        bitmap?.close();
    };
}
export function sharedProfile(main, data) {
    const profile = data.profile || data;
    const nickname = profile.nickname || data.nickname || data.user?.nickname || '校园观察员';
    main.innerHTML = `<div class="narrow">${back('#home', '返回首页')}${profileHeading(nickname, profile, data.badges || profile.badges || [], false)}</div>`;
}
export function unavailableProfile(main) {
    main.innerHTML = `<div class="narrow">${back('#home', '返回首页')}${head('这份主页已不可查看')}</div>`;
}
