import { api, back, btn, busy, esc, icon, img } from './ui.js';
import { mountSightingMap, sightingMapMarkup } from './campus-map.js';

const timeZone = 'Asia/Shanghai';
const dayKey = new Intl.DateTimeFormat('sv-SE', { timeZone, year: 'numeric', month: '2-digit', day: '2-digit' });
const dayLabel = new Intl.DateTimeFormat('zh-CN', { timeZone, month: 'long', day: 'numeric' });
const clock = new Intl.DateTimeFormat('zh-CN', { timeZone, hour: '2-digit', minute: '2-digit', hourCycle: 'h23' });

function journalDock(href, label) {
    return `<div class="journal-dock">${btn(href, label, 'camera')}</div>`;
}

function photo(s, size = 'thumb') {
    return `<div class="journal-photo" data-journal-photo="${Number(s.id)}">
        ${img(`/media/${size}/${Number(s.id)}.jpg`, s.cat_name || '猫咪目击照片', 'loading="lazy"')}
    </div>`;
}

function diaryLink(s) {
    return `#journal/${Number(s.cat_id)}/${Number(s.id)}`;
}

function feedCard(s) {
    return `<a class="journal-tile" href="${diaryLink(s)}">${photo(s)}
        <div class="journal-caption"><strong>${esc(s.cat_name)}</strong>
        <time datetime="${esc(s.observed_at)}">${clock.format(new Date(s.observed_at))}</time></div>
        <p>${esc(s.note || s.area)}</p></a>`;
}

function feedDays(sightings) {
    const groups = new Map();
    for (const s of sightings) {
        const day = dayKey.format(new Date(s.observed_at));
        if (!groups.has(day)) groups.set(day, []);
        groups.get(day).push(s);
    }
    const today = dayKey.format(new Date());
    const yesterday = dayKey.format(new Date(Date.now() - 86400000));
    return [...groups].map(([key, entries]) => {
        const day = key === today ? '今天' : key === yesterday ? '昨天' : dayLabel.format(new Date(entries[0].observed_at));
        const stamp = key === today || key === yesterday ? `<time datetime="${key}">${key.slice(5).replace('-', ' / ')}</time>` : '';
        return `<section class="journal-day"><h2>${day}${stamp}</h2>
            <div class="journal-grid">${entries.map(feedCard).join('')}</div></section>`;
    }).join('');
}

function homeOverview(data) {
    const counts = [['cats', '已建档', '只'], ['active', '近30天见过', '只'], ['pending', '待辨认', '条']];
    const tools = [
        ['map', 'pin', '校园猫地图'], ['lookup', 'image', '照片查查'], ['agent', 'cat', '猫猫助手'],
        ['community', 'chat', '待辨认'], ['surveys', 'survey', '定点观察'], ['guide', 'guide', '拍摄指南'],
    ];
    const inbox = Number(data?.community_inbox) || 0;
    return `<dl class="field-counts journal-counts" aria-label="校园目击统计">
            ${counts.map(([key, label, unit]) => `<div><dt>${label}</dt>
                <dd>${data?.stats ? Number(data.stats[key]) : '—'}<small>${unit}</small></dd></div>`).join('')}
        </dl>
        <div class="journal-tools" role="group" aria-label="常用功能">
            ${tools.map(([url, symbol, label]) => {
                const item = `<span class="journal-tool-icon">${icon(symbol)}</span><span>${label}</span>`;
                if (url === 'agent')
                    return `<button type="button" id="journal-agent" aria-haspopup="dialog" aria-controls="agent-drawer">${item}</button>`;
                const count = url === 'community' && inbox > 0 ? `<span class="journal-tool-count" aria-label="${inbox} 项可参与">${inbox}</span>` : '';
                return `<a href="#${url}">${item}${count}</a>`;
            }).join('')}
        </div>`;
}

export function feedPage(main, data, { overview, retry, openAgent }) {
    const favorite = data?.favorite;
    const favoriteCard = favorite ? `<a class="journal-favorite" href="${diaryLink(favorite)}">${photo(favorite)}
        <div><strong>${esc(favorite.cat_name)}的最近目击</strong><span>来自你的收藏</span></div>${icon('chevron')}</a>` : '';
    const content = data?.recent.length ? feedDays(data.recent) : data ? `
        <section class="journal-welcome">
            <img src="/assets/field-cat.jpg" alt="一只猫在阳光下歇息" fetchpriority="high">
            <div><h2>第一条日记等你来写</h2><p>在校园遇见猫咪时，拍张照片，记下那一刻。</p></div>
        </section>` : `<div class="journal-unavailable" role="status">
            <h2>${retry ? '暂时无法读取日记' : '正在读取校园日记…'}</h2>
        </div>`;
    main.innerHTML = `<div class="journal-layout">
        <div class="journal-title">
            <div><p>沈阳理工大学</p><h1>校园猫图鉴</h1></div>
            <a class="journal-search" href="#atlas/search" aria-label="搜索校园猫" title="搜索校园猫">${icon('search')}</a>
        </div>
        ${homeOverview(overview)}
        ${retry ? '<button type="button" class="btn light journal-retry" id="journal-retry">重新读取首页</button>' : ''}
        <section aria-labelledby="journal-feed-heading">
            <h2 class="journal-feed-heading" id="journal-feed-heading">校园猫日记</h2>
            ${favoriteCard}
            ${content}
        </section>
    </div>`;
    if (retry) main.querySelector('#journal-retry').onclick = retry;
    main.querySelector('#journal-agent').onclick = openAgent;
}

export function diaryPage(main, { cat, sightings }, session, selected) {
    const id = Number(cat.id);
    const favorite = typeof cat.saved === 'boolean'
        ? `<button type="button" class="journal-save" aria-pressed="${cat.saved}"></button>`
        : !session ? `<a class="journal-save" href="#login/journal/${id}">登录后收藏</a>` : '';
    const confirmed = sightings.filter(s => s.status === 'confirmed');
    const active = confirmed.find(s => Number(s.id) === selected) ?? confirmed[0];
    const timeline = confirmed.map(s => {
        const when = new Date(s.observed_at);
        return `<li id="journal-entry-${Number(s.id)}" ${Number(s.id) === selected ? 'class="selected-entry"' : ''}>
            <div class="journal-when"><time datetime="${esc(s.observed_at)}">${dayLabel.format(when)}</time>
            <span>${clock.format(when)}</span></div>
            ${photo(s, 'crop')}
            ${s.note ? `<p>${esc(s.note)}</p>` : ''}
            ${s.area ? `<small>${icon('pin')}${esc(s.area)}</small>` : ''}
            ${s === active ? sightingMapMarkup(s) : `<a class="link" href="${diaryLink(s)}">查看目击详情</a>`}</li>`;
    }).join('');
    main.innerHTML = `<div class="journal-layout journal-detail">
        <div class="journal-topline">${back('#home', '校园日记')}<a class="link" href="#cat/${id}">查看档案 ${icon('chevron')}</a></div>
        <div class="journal-profile">
            ${img(cat.thumbnail_url || cat.photo_url, '', 'class="journal-avatar" aria-hidden="true"')}
            <div><h1>${esc(cat.name)}</h1><p>${[cat.coat, cat.area].filter(Boolean).map(esc).join(' · ')}</p></div>
            ${favorite}
        </div>
        <section aria-label="目击时间线">
            <div class="journal-section-title"><h2>目击时间线</h2><span>从近到远</span></div>
            <ol class="journal-timeline">${timeline}</ol>
        </section>
        ${journalDock('#record/' + id, '我也遇见它了')}
    </div>`;
    const cleanup = mountSightingMap(main.querySelector('.sighting-map'), active);
    const button = main.querySelector('button.journal-save');
    if (button) {
        const show = saved => {
            button.setAttribute('aria-pressed', String(saved));
            button.innerHTML = icon('bookmark') + (saved ? '已收藏' : '收藏');
        };
        show(cat.saved);
        button.onclick = () => busy(button, async () => {
            const result = await api('/cats/' + id + '/favorite', { saved: button.getAttribute('aria-pressed') !== 'true' });
            show(result.saved);
        });
    }
    return cleanup;
}
