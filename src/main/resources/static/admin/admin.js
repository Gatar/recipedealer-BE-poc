'use strict';

// Admin dashboard. The browser keeps the admin's Basic login for this origin and sends it with every request.

// absolute: a page opened as https://user:pass@host/admin/ would otherwise resolve credentials into fetch URLs
const API = location.origin + '/v1/admin';
const state = {households: [], loaded: {}};
const DEFAULT_HOUSEHOLD = '00000000-0000-7000-8000-000000000001';
// deleted accounts keep no name (V24)
const DELETED_ACCOUNT = '(usunięte konto)';

// --- helpers ---

async function api(path, options = {}) {
    const init = {...options, headers: {...(options.headers || {})}};
    if (init.body !== undefined && typeof init.body !== 'string') {
        init.body = JSON.stringify(init.body);
        init.headers['Content-Type'] = 'application/json';
    }
    const response = await fetch(API + path, init);
    if (!response.ok) {
        let message = response.status + ' ' + response.statusText;
        try {
            const error = await response.json();
            message = (error.error || message) + (error.details ? ': ' + error.details.join('; ') : '');
        } catch (e) { /* no JSON body */ }
        throw new Error(message);
    }
    // 202 / 204 and other answers may come without a body
    const text = await response.text();
    return text ? JSON.parse(text) : null;
}

function el(tag, attrs = {}, ...children) {
    const node = document.createElement(tag);
    for (const [key, value] of Object.entries(attrs)) {
        if (value === undefined || value === null || value === false) continue;
        if (key === 'class') node.className = value;
        else if (key.startsWith('on')) node.addEventListener(key.slice(2), value);
        else if (value === true) node.setAttribute(key, '');
        else node.setAttribute(key, value);
    }
    for (const child of children.flat(Infinity)) {
        if (child === null || child === undefined || child === false) continue;
        node.append(child instanceof Node ? child : document.createTextNode(String(child)));
    }
    return node;
}

let toastTimer;
function toast(message, error = false) {
    const box = document.getElementById('toast');
    box.textContent = message;
    box.className = 'toast' + (error ? ' error' : '');
    clearTimeout(toastTimer);
    toastTimer = setTimeout(() => box.classList.add('hidden'), error ? 8000 : 3500);
}

async function run(action, success) {
    try {
        const result = await action();
        if (success) toast(success);
        return result;
    } catch (e) {
        toast(e.message, true);
        throw e;
    }
}

const dateFormat = new Intl.DateTimeFormat('pl-PL', {dateStyle: 'short', timeStyle: 'short'});
const date = value => value ? dateFormat.format(new Date(value)) : '–';
const usd = (value, digits = 4) => value === null || value === undefined ? '–' : '$' + Number(value).toFixed(digits);
const bytes = value => value >= 1 << 30 ? (value / (1 << 30)).toFixed(2) + ' GB'
    : value >= 1 << 20 ? (value / (1 << 20)).toFixed(1) + ' MB' : Math.round(value / 1024) + ' kB';
// the end: UUIDv7 ids made close together share their first (time) characters
const short = id => id ? '…' + id.slice(-8) : '–';

function table(id, headers, rows, empty = 'Brak danych.') {
    const node = document.getElementById(id);
    node.replaceChildren();
    if (rows.length === 0) {
        node.append(el('tbody', {}, el('tr', {}, el('td', {class: 'empty'}, empty))));
        return;
    }
    node.append(el('thead', {}, el('tr', {}, headers.map(h => {
        const [label, cls] = Array.isArray(h) ? h : [h];
        return el('th', {class: cls}, label);
    }))));
    node.append(el('tbody', {}, rows));
}

function householdName(id) {
    const household = state.households.find(h => h.householdId === id);
    return household ? household.name : short(id);
}

// --- households (also the filters of the other tabs) ---

async function loadHouseholds() {
    state.households = await api('/households');
    const live = state.households.filter(h => !h.deletedAt);
    for (const select of document.querySelectorAll('.household-filter')) {
        const current = select.value;
        select.replaceChildren(el('option', {value: ''}, 'wszystkie'),
            ...state.households.map(h => el('option', {value: h.householdId}, h.name + (h.deletedAt ? ' (usunięty)' : ''))));
        select.value = current;
    }
    for (const select of document.querySelectorAll('.household-select')) {
        select.replaceChildren(...live.map(h => el('option', {value: h.householdId}, h.name)));
    }
}

// --- limits (V26: plans, household overrides, template) ---

const LIMITS = [
    ['recipes', 'Przepisy (żywe)', u => u.recipes],
    ['aiTotal', 'Przepisy AI łącznie', u => u.aiTotal],
    ['aiMonthly', 'Przepisy AI w miesiącu', u => u.aiThisMonth],
    ['capturesPerDay', 'Zrzuty / 24 h (od etapu 2)', u => u.capturesToday],
    ['aiMissesPerDay', 'Wtopy AI / 24 h', u => u.aiMissesToday],
    ['devices', 'Urządzenia (od etapu 4)', u => u.devices],
    ['llmBudgetUsd', 'Bezpiecznik USD / miesiąc', u => usd(u.llmSpentUsd, 4)],
];
const MONEY = key => key === 'llmBudgetUsd';
const limitText = (key, value) => value === null || value === undefined ? '∞'
    : MONEY(key) ? usd(value, 2) : String(Number(value));
const PLAN_NAMES = {free: 'free', premium: 'premium'};

function limitInput(value, key) {
    return el('input', {type: 'number', min: '0', step: MONEY(key) ? '0.01' : '1', class: 'small',
        value: value ?? '', placeholder: 'bez limitu'});
}

const numberOrNull = input => input.value === '' ? null : Number(input.value);
// a date input means "until the end of that day" in the browser's (Polish) time
const endOfDay = value => value ? new Date(value + 'T23:59:59').toISOString() : null;
const dayOf = instant => {
    if (!instant) return '';
    const d = new Date(instant);
    return d.getFullYear() + '-' + String(d.getMonth() + 1).padStart(2, '0') + '-' + String(d.getDate()).padStart(2, '0');
};

/** One effective limit in the households table: usage / limit, * for an override. */
function limitCell(h, key, used) {
    const limit = h.limits[key];
    const overridden = limit.source === 'override';
    return el('td', {class: 'num', title: overridden ? 'nadpisanie' + (limit.overrideUntil ? ' do ' + date(limit.overrideUntil) : '') : 'plan'},
        used, ' / ', limitText(key, limit.value), overridden ? '*' : '');
}

/** Rows of setting inputs (household overrides or the template): checkbox "set", value, until. */
function settingRows(settings, extra) {
    return LIMITS.map(([key, label]) => {
        const current = settings[key];
        const set = el('input', {type: 'checkbox', checked: !!current});
        const value = limitInput(current ? current.value : null, key);
        const until = el('input', {type: 'date', value: current ? dayOf(current.until) : ''});
        const toggle = () => { value.disabled = !set.checked; until.disabled = !set.checked; };
        set.addEventListener('change', toggle);
        toggle();
        const row = el('tr', {}, el('td', {}, label), ...(extra ? extra(key) : []),
            el('td', {}, el('label', {class: 'check'}, set, ' nadpisz')), el('td', {}, value), el('td', {}, until));
        row.read = () => set.checked ? {value: numberOrNull(value), until: endOfDay(until.value)} : null;
        row.key = key;
        return row;
    });
}

function changesTable(id, changes, withPlan) {
    const value = (v, until) => v === null ? '(plan)' : (v === 'unlimited' ? '∞' : v) + (until ? ' do ' + date(until) : '');
    table(id, ['Kiedy', ...(withPlan ? ['Gdzie'] : []), 'Limit', 'Było', 'Jest', 'Kto'], changes.map(c => el('tr', {},
        el('td', {class: 'nowrap'}, date(c.changedAt)),
        ...(withPlan ? [el('td', {}, c.scope === 'plan' ? 'plan ' + c.plan : 'szablon')] : []),
        el('td', {}, (LIMITS.find(l => l[0] === c.limit) || [c.limit, c.limit])[1]),
        el('td', {}, c.scope === 'plan' ? c.oldValue === 'unlimited' ? '∞' : c.oldValue : value(c.oldValue, c.oldUntil)),
        el('td', {}, c.scope === 'plan' ? c.newValue === 'unlimited' ? '∞' : c.newValue : value(c.newValue, c.newUntil)),
        el('td', {}, c.changedBy))), 'Brak zmian.');
}

function renderHouseholds() {
    const rows = state.households.map(h => {
        const name = el('input', {class: 'name', value: h.name, maxlength: '100'});
        const fuse = h.limits.llmBudgetUsd.value;
        const spent = Number(h.usage.llmSpentUsd);
        const share = fuse ? Math.min(1, spent / Number(fuse)) : 0;
        const bar = el('div');
        bar.style.width = Math.round(share * 100) + '%';
        const save = el('button', {onclick: async () => {
            const body = {name: name.value.trim()};
            await run(() => api('/households/' + h.householdId, {method: 'PATCH', body}), 'Zapisano dom „' + body.name + '”.');
            await refresh('households');
        }}, 'Zapisz');
        const tester = el('label', {class: 'nowrap', title: 'Do pomijania w pomiarach; aplikacja tego nie widzi'},
            el('input', {type: 'checkbox', checked: h.tester, onchange: async e => {
                const body = {tester: e.target.checked};
                try {
                    await run(() => api('/households/' + h.householdId, {method: 'PATCH', body}), 'Dom „' + h.name + '”: '
                        + (body.tester ? 'oznaczony jako tester Google.' : 'bez oznaczenia testera Google.'));
                } finally {
                    await refresh('households');
                }
            }}), ' tester Google');
        const limits = el('button', {class: 'secondary', onclick: () => openLimits(h.householdId, h.name)}, 'Limity');
        const remove = h.householdId === DEFAULT_HOUSEHOLD ? null : el('button', {class: 'danger', onclick: async () => {
            if (!confirm('Usunąć dom „' + h.name + '” razem z ' + h.persons + ' osobami? Ich urządzenia zostaną wstrzymane, '
                + 'oryginały i zrzuty bez przepisu znikną od razu, a właściciel może przywrócić dom przez 30 dni '
                + '(dom bez przepisów znika od razu na stałe).')) return;
            await run(() => api('/households/' + h.householdId, {method: 'DELETE'}), 'Usunięto dom „' + h.name + '”.');
            await refresh('households');
        }}, 'Usuń');
        const restorable = h.deletedAt && h.purgeAfter && new Date(h.purgeAfter) > new Date();
        const restore = restorable ? el('button', {onclick: async () => {
            if (!confirm('Przywrócić dom „' + h.name + '”? Jego urządzenia zaczną znowu działać.')) return;
            await run(() => api('/households/' + h.householdId + '/restore', {method: 'POST'}), 'Przywrócono dom „' + h.name + '”.');
            await refresh('households');
        }}, 'Przywróć') : null;
        const codeLogins = h.ownerLogins.filter(login => login.includes('(email,'));
        const loginCode = h.householdId === DEFAULT_HOUSEHOLD || codeLogins.length === 0 ? null
            : el('button', {class: 'secondary', onclick: async () => {
                const address = codeLogins.some(login => login.endsWith('backup)'))
                    && confirm('Wysłać kod na adres zapasowy? (Anuluj = adres główny)') ? 'backup' : 'primary';
                if (address === 'primary' && !codeLogins.some(login => login.endsWith('primary)'))) {
                    alert('Główny sposób logowania to Google: kod można wysłać tylko na adres zapasowy.');
                    return;
                }
                if (!confirm('Wysłać kod logowania na adres ' + (address === 'backup' ? 'zapasowy' : 'główny') + ' właściciela?')) return;
                await run(() => api('/households/' + h.householdId + '/login-code', {method: 'POST', body: {address}}),
                    'Wysłano kod logowania.');
            }}, 'Kod logowania');
        const purgeNow = h.householdId === DEFAULT_HOUSEHOLD || (h.deletedAt && !restorable) ? null
            : el('button', {class: 'danger', onclick: async () => {
                if (!confirm('Usunąć dom „' + h.name + '” NA STAŁE, od razu (na prośbę właściciela)? Wszystkie dane domu '
                    + 'znikną bez możliwości przywrócenia.')) return;
                await run(() => api('/households/' + h.householdId + '/purge', {method: 'POST'}),
                    'Dom „' + h.name + '” usunięty na stałe.');
                await refresh('households');
            }}, 'Usuń na stałe');
        const ai = h.limits.aiMonthly.value !== null || h.limits.aiTotal.value === null
            ? limitCell(h, 'aiMonthly', h.usage.aiThisMonth) : limitCell(h, 'aiTotal', h.usage.aiTotal);
        return el('tr', {class: h.deletedAt ? 'deleted' : null},
            el('td', {}, name, el('div', {class: 'muted'}, short(h.householdId)),
                el('div', {class: h.tester ? 'badge warn' : 'muted'}, tester)),
            el('td', {}, h.ownerName || el('span', {class: 'muted'}, 'brak'),
                ...h.ownerLogins.map(login => el('div', {class: 'muted'}, login))),
            el('td', {}, el('span', {class: 'badge' + (h.plan === 'premium' ? ' warn' : '')}, PLAN_NAMES[h.plan] || h.plan),
                h.plan === 'premium' ? el('div', {class: 'muted'}, h.premiumUntil ? 'do ' + date(h.premiumUntil) : 'bez końca') : null),
            limitCell(h, 'recipes', h.usage.recipes),
            ai,
            el('td', {class: 'num'}, h.usage.aiCredits),
            limitCell(h, 'aiMissesPerDay', h.usage.aiMissesToday),
            el('td', {class: 'num', title: h.limits.llmBudgetUsd.source === 'override' ? 'nadpisanie' : 'plan'},
                usd(spent, 4), ' / ', limitText('llmBudgetUsd', fuse), h.limits.llmBudgetUsd.source === 'override' ? '*' : '',
                fuse ? el('div', {class: 'progress' + (share >= 1 ? ' over' : '')}, bar) : null),
            el('td', {class: 'num'}, h.persons),
            limitCell(h, 'devices', h.usage.devices),
            el('td', {class: 'num'}, h.captures),
            el('td', {class: 'nowrap'}, date(h.createdAt), h.deletedAt ? el('div', {}, 'usunięty ' + date(h.deletedAt)) : null,
                restorable ? el('div', {class: 'muted'}, 'do przywrócenia do ' + date(h.purgeAfter)) : null),
            el('td', {class: 'actions'}, h.deletedAt ? [restore, loginCode, purgeNow].filter(Boolean)
                : [save, limits, loginCode, remove, purgeNow].filter(Boolean)));
    });
    table('households-table', ['Nazwa', 'Właściciel', 'Plan', ['Przepisy', 'num'], ['AI', 'num'], ['Kredyty AI', 'num'],
        ['Wtopy 24 h', 'num'], ['Claude w miesiącu / bezpiecznik', 'num'], ['Osoby', 'num'], ['Urządz.', 'num'],
        ['Zrzuty', 'num'], 'Utworzony', ''], rows);
}

// --- limits of one household (dialog) ---

async function openLimits(householdId, name) {
    document.getElementById('limits-title').textContent = 'Limity: ' + name;
    const dialog = document.getElementById('limits-dialog');
    await renderLimits(householdId);
    if (!dialog.open) dialog.showModal();
}

async function renderLimits(householdId) {
    const v = await run(() => api('/households/' + householdId + '/limits'));
    const body = document.getElementById('limits-body');
    const overrides = Object.fromEntries(v.limits.filter(l => l.override).map(l => [l.limit, l.override]));
    const byKey = Object.fromEntries(v.limits.map(l => [l.limit, l]));
    const rows = settingRows(overrides, key => {
        const l = byKey[key];
        const expired = l.override && l.source === 'plan';
        return [el('td', {class: 'num'}, limitText(key, l.planValue)),
            el('td', {class: 'num'}, el('strong', {}, limitText(key, l.value)), ' ',
                el('span', {class: 'badge' + (expired ? ' bad' : '')}, l.source === 'override' ? 'nadpisanie' : expired ? 'wygasło' : 'plan')),
            el('td', {class: 'num'}, (LIMITS.find(x => x[0] === key))[2](v.usage))];
    });
    const saveLimits = el('button', {onclick: async () => {
        const changes = {};
        for (const row of rows) changes[row.key] = row.read();
        await run(() => api('/households/' + householdId + '/limits', {method: 'PATCH', body: changes}), 'Zapisano limity.');
        await renderLimits(householdId);
        await refresh('households');
    }}, 'Zapisz limity');

    const premiumUntil = el('input', {type: 'date'});
    const premiumNote = el('input', {placeholder: 'notatka (np. tester)', maxlength: '500'});
    const grantPremium = el('button', {onclick: async () => {
        await run(() => api('/households/' + householdId + '/entitlements', {method: 'POST',
            body: {endsAt: endOfDay(premiumUntil.value), note: premiumNote.value}}), 'Nadano premium.');
        await renderLimits(householdId);
        await refresh('households');
    }}, 'Nadaj premium');
    const amount = el('input', {type: 'number', min: '1', max: '10000', step: '1', class: 'small', placeholder: 'ile'});
    const grantNote = el('input', {placeholder: 'notatka', maxlength: '500'});
    const grantAi = el('button', {onclick: async () => {
        await run(() => api('/households/' + householdId + '/ai-grants', {method: 'POST',
            body: {amount: Number(amount.value), note: grantNote.value}}), 'Doładowano przepisy AI.');
        await renderLimits(householdId);
        await refresh('households');
    }}, 'Doładuj');

    const entitlements = el('table');
    const grants = el('table');
    const users = el('table');
    const changes = el('table', {id: 'limit-changes-table'});
    body.replaceChildren(
        el('p', {}, 'Plan: ', el('strong', {}, v.plan), v.plan === 'premium'
            ? ' (' + (v.premiumUntil ? 'do ' + date(v.premiumUntil) : 'bez końca') + ')' : '',
            ' · AI łącznie ' + v.usage.aiTotal + ', w tym miesiącu ' + v.usage.aiThisMonth + ', w toku ' + v.usage.aiReserved
            + ', kredyty ' + v.usage.aiCredits),
        el('h3', {}, 'Limity'),
        el('p', {class: 'muted'}, 'Zaznacz „nadpisz”, żeby dom miał własną wartość (puste pole = bez limitu), opcjonalnie do dnia '
            + '(włącznie). Odznacz, żeby wrócić do wartości planu.'),
        el('div', {class: 'table-wrap'}, el('table', {},
            el('thead', {}, el('tr', {}, ['Limit', 'Plan', 'Efektywnie', 'Zużycie', '', 'Wartość', 'Do dnia']
                .map(h => el('th', {}, h)))),
            el('tbody', {}, rows))),
        el('div', {class: 'actions spaced'}, saveLimits),
        el('h3', {}, 'Premium'),
        el('div', {class: 'inline-form'}, el('label', {class: 'muted'}, 'do dnia (puste = bez końca) ', premiumUntil),
            premiumNote, grantPremium),
        el('div', {class: 'table-wrap spaced'}, entitlements),
        el('h3', {}, 'Doładowania AI'),
        el('div', {class: 'inline-form'}, amount, grantNote, grantAi),
        el('div', {class: 'table-wrap spaced'}, grants),
        el('h3', {}, 'Przepisy AI według osób'),
        el('div', {class: 'table-wrap'}, users),
        el('h3', {}, 'Historia zmian limitów'),
        el('div', {class: 'table-wrap'}, changes));

    const fill = (node, headers, rowList, empty) => {
        node.replaceChildren();
        node.append(el('thead', {}, el('tr', {}, headers.map(h => el('th', {}, h)))));
        node.append(el('tbody', {}, rowList.length ? rowList : el('tr', {}, el('td', {class: 'empty'}, empty))));
    };
    fill(entitlements, ['Źródło', 'Od', 'Do', 'Stan', 'Notatka', 'Kto', ''], v.entitlements.map(e => el('tr', {},
        el('td', {}, e.source), el('td', {class: 'nowrap'}, date(e.startsAt)), el('td', {class: 'nowrap'}, e.endsAt ? date(e.endsAt) : 'bez końca'),
        el('td', {}, e.state === 'active' ? 'aktywne' : 'odwołane'), el('td', {}, e.note || ''), el('td', {}, e.createdBy),
        el('td', {}, e.state === 'active' && e.source !== 'play' ? el('button', {class: 'danger', onclick: async () => {
            if (!confirm('Odwołać premium?')) return;
            await run(() => api('/households/' + householdId + '/entitlements/' + e.entitlementId, {method: 'DELETE'}),
                'Odwołano premium.');
            await renderLimits(householdId);
            await refresh('households');
        }}, 'Odwołaj') : null))), 'Brak.');
    fill(grants, ['Kiedy', 'Ile', 'Źródło', 'Notatka', 'Kto'], v.grants.map(g => el('tr', {},
        el('td', {class: 'nowrap'}, date(g.createdAt)), el('td', {class: 'num'}, '+' + g.amount), el('td', {}, g.source),
        el('td', {}, g.note || ''), el('td', {}, g.createdBy || ''))), 'Brak.');
    fill(users, ['Osoba', 'W tym miesiącu', 'Łącznie'], v.aiByPerson.map(u => el('tr', {},
        el('td', {}, u.name || DELETED_ACCOUNT), el('td', {class: 'num'}, u.aiThisMonth), el('td', {class: 'num'}, u.aiTotal))),
        'Brak przepisów AI.');
    changesTable('limit-changes-table', v.changes, false);
}

// --- plans and the template ---

async function loadPlans() {
    const v = await api('/plans');
    const inputs = {};
    const rows = LIMITS.map(([key, label]) => el('tr', {}, el('td', {}, label),
        ...Object.keys(v.plans).map(plan => {
            const input = limitInput(v.plans[plan][key], key);
            (inputs[plan] = inputs[plan] || {})[key] = input;
            return el('td', {}, input);
        })));
    const saves = el('tr', {}, el('td', {}), ...Object.keys(v.plans).map(plan => el('td', {}, el('button', {onclick: async () => {
        const body = Object.fromEntries(Object.entries(inputs[plan]).map(([key, input]) => [key, numberOrNull(input)]));
        if (!confirm('Zmienić plan ' + plan + '? Zmiana działa od razu dla wszystkich domów na tym planie.')) return;
        await run(() => api('/plans/' + plan, {method: 'PATCH', body}), 'Zapisano plan ' + plan + '.');
        await refresh('plans');
    }}, 'Zapisz ' + plan))));
    table('plans-table', ['Limit', ...Object.keys(v.plans)], [...rows, saves]);

    const templateRows = settingRows(v.template);
    const saveTemplate = el('tr', {}, el('td', {colspan: '4'}, el('button', {onclick: async () => {
        const body = {};
        for (const row of templateRows) body[row.key] = row.read();
        await run(() => api('/limit-template', {method: 'PATCH', body}), 'Zapisano szablon.');
        await refresh('plans');
    }}, 'Zapisz szablon')));
    table('template-table', ['Limit', '', 'Wartość', 'Do dnia'], [...templateRows, saveTemplate]);
    changesTable('plan-changes-table', v.changes, true);
}

// --- alarms ---

async function loadAlarms() {
    const alarms = await api('/alarms');
    table('alarms-table', ['Kiedy', 'Rodzaj', 'Dom', 'Zrzut', 'Opis', ''], alarms.map(a => el('tr', {class: a.resolvedAt ? 'deleted' : null},
        el('td', {class: 'nowrap'}, date(a.createdAt)), el('td', {}, a.kind), el('td', {}, a.householdId ? householdName(a.householdId) : '–'),
        el('td', {}, a.captureId || '–'), el('td', {class: 'wrap'}, a.message),
        el('td', {class: 'actions'}, a.resolvedAt ? 'rozwiązany ' + date(a.resolvedAt) : el('button', {class: 'secondary', onclick: async () => {
            await run(() => api('/alarms/' + a.alarmId + '/resolve', {method: 'POST'}), 'Oznaczono jako rozwiązany.');
            await refresh('overview');
        }}, 'Rozwiązany')))), 'Brak alarmów.');
    return alarms.filter(a => !a.resolvedAt).length;
}

// --- overview ---

async function loadOverview() {
    const o = await api('/overview');
    const login = await api('/login-settings');
    document.getElementById('email-login-switch').checked = login.emailLoginDisabled;
    document.getElementById('review-login-switch').checked = login.reviewLoginEnabled;
    document.getElementById('review-login-switch').disabled = !login.reviewLoginConfigured && !login.reviewLoginEnabled;
    document.getElementById('review-login-status').textContent = login.reviewLoginConfigured
        ? '' : 'Adres i kod recenzentów nie są ustawione na serwerze (AUTH_REVIEW_EMAIL, AUTH_REVIEW_CODE).';
    const client = await api('/client-settings');
    document.getElementById('social-media-switch').checked = client.socialVideoMediaDisabled;
    document.getElementById('crash-reports-switch').checked = client.crashReportsDisabled;
    document.getElementById('feedback-switch').checked = client.feedbackEnabled === true;
    loadFeedbackCount().catch(() => {});
    const openAlarms = await loadAlarms();
    const card = (label, value, sub) => el('div', {class: 'card'},
        el('div', {class: 'label'}, label), el('div', {class: 'value'}, value), sub ? el('div', {class: 'sub'}, sub) : null);
    document.getElementById('overview-cards').replaceChildren(
        card('Alarmy', openAlarms, openAlarms ? 'do sprawdzenia' : 'brak'),
        card('Domy', o.households),
        card('Osoby', o.persons),
        card('Urządzenia', o.devices),
        card('Przepisy', o.recipes, o.deletedRecipes + ' usuniętych'),
        card('Zrzuty', o.captures),
        card('Pliki', bytes(o.blobBytes), o.blobs + ' plików'),
        card('Claude w tym miesiącu', usd(o.llmCostThisMonthUsd, 2)),
        card('Claude łącznie', usd(o.llmCostTotalUsd, 2)));
    const check = o.lastApiKeyCheck;
    document.getElementById('api-key-status').textContent = check
        ? 'Ostatni test ' + date(check.checkedAt) + ': ' + (check.success ? 'działa' : 'błąd (' + check.errorType + ')')
        : 'Klucz nie był jeszcze sprawdzany.';
    document.getElementById('overview-statuses').replaceChildren(
        ...Object.entries(o.capturesByStatus).map(([status, count]) =>
            el('span', {class: 'badge' + (status === 'needs_attention' ? ' warn' : '')}, status + ': ' + count)),
        el('div', {class: 'muted'}, 'Czas serwera: ' + date(o.serverTime)));
}

// --- persons and devices ---

async function loadPersons() {
    const household = document.querySelector('.household-filter[data-for=persons]').value;
    const deleted = document.getElementById('persons-deleted').checked;
    const persons = await api('/persons?deleted=' + deleted + (household ? '&householdId=' + household : ''));
    table('persons-table', ['Osoba', 'Dom', 'Rola', ['Urządzenia', 'num'], 'Ostatnio aktywna', 'Utworzona', ''],
        persons.map(p => {
            const name = el('input', {class: 'name', value: p.name || '', maxlength: '50', disabled: !!p.deletedAt});
            const rename = el('button', {class: 'secondary', onclick: async () => {
                const value = name.value.trim();
                if (value === p.name) return;
                await run(() => api('/persons/' + p.personId, {method: 'PATCH', body: {name: value}}), 'Nowe imię: ' + value + '.');
                await refresh('persons');
            }}, 'Zapisz imię');
            // the owner is never removed here: it hands the household over or deletes it in the app
            const remove = p.owner ? null : el('button', {class: 'danger', onclick: async () => {
                if (!confirm('Usunąć osobę „' + p.name + '”? Jej imię i urządzenia zostaną trwale usunięte; '
                    + 'przepisy zostają w domu bez autora. Tego nie da się cofnąć.')) return;
                await run(() => api('/persons/' + p.personId, {method: 'DELETE'}), 'Usunięto ' + p.name + '.');
                await refresh('persons');
            }}, 'Usuń');
            const role = p.owner ? el('span', {class: 'badge'}, 'właściciel')
                : p.formerOwner ? el('span', {class: 'badge warn', title: 'może przejąć dom bez właściciela'}, 'był właścicielem')
                : '';
            return el('tr', {class: p.deletedAt ? 'deleted' : null},
                el('td', {}, p.deletedAt ? (p.name || DELETED_ACCOUNT) : name), el('td', {}, p.householdName),
                el('td', {}, role), el('td', {class: 'num'}, p.devices),
                el('td', {class: 'nowrap'}, date(p.lastUsedAt)), el('td', {class: 'nowrap'}, date(p.createdAt)),
                el('td', {class: 'actions'}, p.deletedAt ? 'usunięta ' + date(p.deletedAt) : [rename, remove]));
        }));
}

async function loadDevices() {
    const household = document.querySelector('.household-filter[data-for=devices]').value;
    const revoked = document.getElementById('devices-revoked').checked;
    const devices = (await api('/devices'))
        .filter(d => (!household || d.householdId === household) && (revoked || !d.revokedAt));
    table('devices-table', ['Urządzenie', 'Osoba', 'Dom', 'Dodane', 'Ostatnio użyte', ''], devices.map(d => {
        const revoke = el('button', {class: 'danger', onclick: async () => {
            if (!confirm('Odłączyć urządzenie „' + d.deviceName + '” (' + d.personName + ')? Może dołączyć ponownie kodem z innego urządzenia domu.')) return;
            await run(() => api('/devices/' + d.deviceId, {method: 'DELETE'}), 'Odwołano urządzenie.');
            await refresh('devices');
        }}, 'Odwołaj');
        const name = el('input', {class: 'name', value: d.deviceName, maxlength: '100'});
        const rename = el('button', {class: 'secondary', onclick: async () => {
            const deviceName = name.value.trim();
            if (deviceName === d.deviceName) return;
            await run(() => api('/devices/' + d.deviceId, {method: 'PATCH', body: {deviceName}}), 'Zmieniono nazwę urządzenia.');
            await refresh('devices');
        }}, 'Zapisz nazwę');
        return el('tr', {class: d.revokedAt ? 'deleted' : null},
            el('td', {}, d.revokedAt ? (d.deviceName || '–') : [name, ' ', rename]), el('td', {}, d.personName || DELETED_ACCOUNT, d.deviceModel ? el('div', {class: 'muted'}, d.deviceModel) : null),
            el('td', {}, householdName(d.householdId)),
            el('td', {class: 'nowrap'}, date(d.createdAt)), el('td', {class: 'nowrap'}, date(d.lastUsedAt)),
            el('td', {class: 'actions'}, d.revokedAt ? 'odwołane ' + date(d.revokedAt) : revoke));
    }));
}

// --- recipes ---

async function loadRecipes() {
    const household = document.querySelector('.household-filter[data-for=recipes]').value;
    const q = document.getElementById('recipes-q').value.trim();
    const deleted = document.getElementById('recipes-deleted').checked;
    const params = new URLSearchParams({deleted});
    if (household) params.set('householdId', household);
    if (q) params.set('q', q);
    const recipes = await api('/recipes?' + params);
    table('recipes-table', ['', 'Tytuł', 'Dom', 'Źródło', ['Wersje', 'num'], 'Dodany', 'Zmieniony'], recipes.map(r =>
        el('tr', {class: 'clickable' + (r.deleted ? ' deleted' : ''), onclick: () => showRecipe(r.recipeId)},
            el('td', {}, r.thumbnailBlob ? el('img', {class: 'thumb', src: API + '/blobs/' + r.thumbnailBlob, alt: '', loading: 'lazy'})
                : el('div', {class: 'thumb'})),
            el('td', {class: 'wrap'}, r.title || (r.deleted ? '(usunięty)' : '(bez tytułu)'), r.needsReview ? el('span', {class: 'badge warn'}, ' do przejrzenia') : null),
            el('td', {}, r.householdName), el('td', {}, r.sourceSummary || '–'),
            el('td', {class: 'num'}, r.revisions), el('td', {class: 'nowrap'}, date(r.createdAt)),
            el('td', {class: 'nowrap'}, date(r.updatedAt)))), 'Brak przepisów.');
}

function groups(list, ordered) {
    return (list || []).map(group => el('div', {},
        group.name ? el('strong', {}, group.name) : null,
        el(ordered ? 'ol' : 'ul', {}, group.items.map(item => el('li', {}, item)))));
}

async function showRecipe(recipeId) {
    const detail = await run(() => api('/recipes/' + recipeId));
    const r = detail.recipe;
    const c = detail.content || {};
    document.getElementById('recipe-title').textContent = r.title || '(bez tytułu)';
    // through el(): nested arrays flattened, missing parts (null) left out
    document.getElementById('recipe-body').replaceChildren(el('div', {},
        el('p', {class: 'muted'}, r.householdName + ' · ' + (r.sourceSummary || '–') + ' · dodany ' + date(r.createdAt)
            + ' · id ' + r.recipeId + (r.deleted ? ' · USUNIĘTY' : '')),
        r.thumbnailBlob ? el('img', {class: 'photo', src: API + '/blobs/' + r.thumbnailBlob, alt: ''}) : null,
        detail.urls.length ? el('p', {}, detail.urls.map(u => el('div', {}, el('a', {href: u, target: '_blank', rel: 'noopener noreferrer'}, u)))) : null,
        detail.tags.length ? el('p', {}, detail.tags.map(t => el('span', {class: 'badge'}, t)), ' ') : null,
        c.servings && c.servings.text ? el('p', {}, 'Porcje: ' + c.servings.text) : null,
        el('h3', {}, 'Składniki'), groups(c.ingredientGroups, false),
        el('h3', {}, 'Przygotowanie'), groups(c.stepGroups, true),
        c.notes && c.notes.length ? [el('h3', {}, 'Notatki'), el('ul', {}, c.notes.map(n => el('li', {}, n)))] : null,
        el('h3', {}, 'Historia (' + detail.revisions.length + ')'),
        el('table', {}, el('tbody', {}, detail.revisions.map(v => el('tr', {},
            el('td', {class: 'nowrap'}, date(v.createdAt)), el('td', {}, v.origin === 'USER' ? 'użytkownik' : 'automat'),
            el('td', {}, v.personName || '–'), el('td', {}, v.head ? el('span', {class: 'badge'}, 'aktualna') : ''),
            el('td', {class: 'muted'}, v.captureId ? 'zrzut ' + short(v.captureId) : ''))))),
        el('h3', {}, 'Treść (JSON)'), el('pre', {}, JSON.stringify(c, null, 2))));
    document.getElementById('recipe-dialog').showModal();
}

// --- captures ---

const selectedCaptures = new Set();

async function loadCaptures() {
    const household = document.querySelector('.household-filter[data-for=captures]').value;
    const status = document.getElementById('captures-status').value;
    const params = new URLSearchParams();
    if (household) params.set('householdId', household);
    if (status) params.set('status', status);
    const captures = await api('/captures?' + params);
    selectedCaptures.clear();
    updateReread();
    table('captures-table', ['', 'Otrzymany', 'Dom', 'Kto', 'Typ', 'Tytuł / źródło', 'Stan', ['Koszt', 'num'], 'Przepisy'],
        captures.map(c => el('tr', {},
            el('td', {}, el('input', {type: 'checkbox', onchange: e => {
                if (e.target.checked) selectedCaptures.add(c.captureId); else selectedCaptures.delete(c.captureId);
                updateReread();
            }})),
            el('td', {class: 'nowrap'}, date(c.receivedAt)),
            el('td', {}, c.householdName),
            el('td', {}, c.personName || DELETED_ACCOUNT, el('div', {class: 'muted'}, c.deviceName)),
            el('td', {}, c.sourceType.toLowerCase(), c.attachments ? el('div', {class: 'muted'}, c.attachments + ' zał.') : null),
            el('td', {class: 'wrap'}, c.title || '(bez tytułu)', c.sourceUrl ? el('div', {class: 'muted'}, c.sourceUrl) : null),
            el('td', {class: 'wrap'}, el('span', {class: 'badge' + (c.status === 'needs_attention' ? ' bad' : c.status === 'done' ? '' : ' warn')}, c.status),
                c.reason ? el('div', {}, c.reason) : null, c.message ? el('div', {class: 'muted'}, c.message) : null),
            el('td', {class: 'num'}, usd(c.llmCostUsd)),
            el('td', {}, c.recipeIds.map(id => el('div', {}, el('a', {href: '#', onclick: e => { e.preventDefault(); showRecipe(id); }}, short(id))))))),
        'Brak zrzutów.');
}

function updateReread() {
    const button = document.getElementById('captures-reread');
    button.disabled = selectedCaptures.size === 0;
    button.textContent = 'Ponownie odczytaj AI (' + selectedCaptures.size + ')';
}

async function reread() {
    if (!confirm('Uruchomić ponowny odczyt AI dla ' + selectedCaptures.size + ' zrzutów? To kosztuje (Haiku, czasem Sonnet).')) return;
    const result = await run(() => api('/llm-extractions', {method: 'POST', body: {captureIds: [...selectedCaptures]}}));
    toast('W kolejce: ' + result.queued.length + (result.skipped.length
        ? '; pominięte: ' + result.skipped.map(s => short(s.captureId) + ' (' + s.error + ')').join(', ') : ''));
    await refresh('captures');
}

// --- costs ---

async function loadCosts() {
    const months = document.getElementById('costs-months').value;
    const rows = await api('/llm-costs?months=' + months);
    const byMonth = {};
    for (const row of rows) byMonth[row.month] = (byMonth[row.month] || 0) + Number(row.costUsd);
    document.getElementById('costs-totals').replaceChildren(...Object.entries(byMonth).map(([month, cost]) =>
        el('div', {class: 'card'}, el('div', {class: 'label'}, month), el('div', {class: 'value'}, usd(cost, 2)))));
    const kinds = {extraction: 'odczyt', tagging: 'tagowanie', translation: 'tłumaczenie', 'api-key-check': 'test klucza',
        'dish-naming': 'nazwa dania', 'dish-image-describe': 'opis dania', 'dish-image-generate': 'obrazek dania'};
    table('costs-table', ['Miesiąc', 'Dom', 'Rodzaj', 'Model', ['Wywołania', 'num'], ['Koszt', 'num']], rows.map(r => el('tr', {},
        el('td', {}, r.month), el('td', {}, r.householdName || '–'), el('td', {}, kinds[r.kind] || r.kind),
        el('td', {}, r.model || '–'), el('td', {class: 'num'}, r.calls), el('td', {class: 'num'}, usd(r.costUsd)))),
        'Brak kosztów w tym okresie.');
}

// --- dish images ---

async function loadDishes() {
    const status = document.getElementById('dishes-status').value;
    const data = await api('/dish-images' + (status ? '?status=' + status : ''));
    const s = data.state;
    const card = (label, value) => el('div', {class: 'card'}, el('div', {class: 'label'}, label), el('div', {class: 'value'}, value));
    document.getElementById('dishes-state').replaceChildren(
        card('Generowanie', !s.enabled ? 'wyłączone' : !s.active ? 'brak klucza BFL' : s.pausedAt ? 'wstrzymane' : 'włączone'),
        card('Dziś', usd(s.spend.today, 3) + ' / ' + usd(s.maxUsdPerDay, 2)),
        card('Ten miesiąc', usd(s.spend.month, 3) + ' / ' + usd(s.maxUsdPerMonth, 2)),
        ...Object.entries(s.statuses).map(([k, n]) => card(k, n)));
    const resume = document.getElementById('dishes-resume');
    resume.classList.toggle('hidden', !s.pausedAt);
    resume.title = s.pauseReason || '';
    if (data.reportedKeys > 0) {
        document.getElementById('dishes-state').prepend(card('Zgłoszone', data.reportedKeys));
    }
    const key = d => encodeURIComponent(d.dishKey);
    document.getElementById('dishes-grid').replaceChildren(...(data.images.length === 0 ? [el('p', {class: 'empty'}, 'Brak obrazków.')]
        : data.images.map(d => {
            const reports = d.reports || [];
            return el('figure', {class: 'dish ' + d.status + (reports.length ? ' reported' : '')},
                d.blobSha256 ? el('img', {src: API + '/blobs/' + d.blobSha256, alt: d.dishKey, title: d.description || '', loading: 'lazy'})
                    : el('div', {class: 'dish-empty'}, d.status),
                el('figcaption', {},
                    el('strong', {}, d.dishKey),
                    el('div', {class: 'muted'}, d.status + ' · ' + d.source + ' · przepisy: ' + d.recipes + ' · ' + usd(d.costUsd, 3)),
                    d.error ? el('div', {class: 'muted wrap'}, d.error) : null,
                    reports.length ? el('ul', {class: 'dish-reports'}, reports.map(r => el('li', {},
                        el('div', {class: 'comment'}, r.comment ? '„' + r.comment + '”' : '(bez komentarza)'),
                        el('div', {class: 'muted'}, date(r.createdAt) + ' · ' + (r.householdName || '–')
                            + (r.recipeTitle ? ' · ' + r.recipeTitle : '')
                            + (r.currentImage ? '' : ' · dotyczy poprzedniego obrazka'))))) : null,
                    el('div', {class: 'actions'},
                        reports.length ? el('button', {onclick: async () => {
                            await run(() => api('/dish-images/' + key(d) + '/resolve-reports', {method: 'POST'}), 'Rozpatrzono.');
                            await refresh('dishes');
                        }}, 'Rozpatrzono') : null,
                        el('button', {class: 'secondary', onclick: async () => {
                            await run(() => api('/dish-images/' + key(d) + '/regenerate', {method: 'POST', body: {}}),
                                'Zlecono nowy obrazek.');
                            await refresh('dishes');
                        }}, d.status === 'blocked' ? 'Odblokuj' : 'Nowy obrazek'),
                        d.status === 'blocked' ? null : el('button', {class: 'danger', onclick: async () => {
                            if (!confirm('Zablokować „' + d.dishKey + '”? Obrazek zniknie ze wszystkich przepisów.')) return;
                            await run(() => api('/dish-images/' + key(d) + '/block', {method: 'POST'}), 'Zablokowano.');
                            await refresh('dishes');
                        }}, 'Zablokuj'))));
        })));
}

// --- backups ---

async function loadBackups() {
    const backups = await api('/backups');
    table('backups-table', ['Nazwa', 'Utworzona', ['Rozmiar', 'num'], ['Przepisy', 'num'], ['Zrzuty', 'num'], ['Pliki', 'num'], ''],
        backups.map(b => {
            const m = b.manifest || {};
            const remove = el('button', {class: 'danger', onclick: async () => {
                if (!confirm('Usunąć kopię „' + b.name + '”? Tego nie da się cofnąć.')) return;
                await run(() => api('/backups/' + encodeURIComponent(b.name), {method: 'DELETE'}), 'Usunięto kopię.');
                await refresh('backups');
            }}, 'Usuń');
            return el('tr', {},
                el('td', {class: 'wrap'}, b.name), el('td', {class: 'nowrap'}, date(m.createdAt)),
                el('td', {class: 'num'}, bytes(b.sizeBytes)), el('td', {class: 'num'}, m.recipes ?? '–'),
                el('td', {class: 'num'}, m.captures ?? '–'), el('td', {class: 'num'}, m.blobs ?? '–'),
                el('td', {class: 'actions'}, el('a', {href: API + '/backups/' + encodeURIComponent(b.name)},
                    el('button', {class: 'secondary', type: 'button'}, 'Pobierz')), remove));
        }), 'Brak kopii.');
}

// --- crash reports (docs/crash-reporting.md in the meta-repo) ---

const CRASH_KINDS = {crash: 'awaria', anr: 'zawieszenie (ANR)', native_crash: 'awaria natywna',
    low_memory: 'brak pamięci', other: 'inne'};
const UUID_PATTERN = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
// the list below the groups: a group (fingerprint + version), a household or a device
let crashSelection = null;

const crashKind = kind => el('span', {class: 'badge' + (kind === 'crash' || kind === 'native_crash' ? ' bad'
    : kind === 'anr' ? ' warn' : '')}, CRASH_KINDS[kind] || kind);
const crashVersion = r => r.appVersion + ' (' + r.versionCode + ')' + (r.buildType === 'release' ? '' : ' · ' + r.buildType);
const crashWhat = r => [r.exceptionClass ? el('div', {}, r.exceptionClass) : null,
    r.topFrame ? el('code', {class: 'frame muted'}, r.topFrame) : null];

async function loadCrashes() {
    const household = document.querySelector('.household-filter[data-for=crashes]').value;
    const device = document.getElementById('crashes-device').value.trim();
    if (device && UUID_PATTERN.test(device)) crashSelection = {deviceId: device};
    else if (household) crashSelection = {householdId: household};
    else if (crashSelection && !crashSelection.fingerprint) crashSelection = null;

    const days = Number(document.getElementById('crashes-days').value);
    const since = new Date(Date.now() - days * 86400000).toISOString();
    const build = document.getElementById('crashes-build').value;
    const groups = await api('/crash-reports/groups?since=' + encodeURIComponent(since) + '&buildType=' + build);
    table('crashes-groups', ['Ostatnio', 'Rodzaj', 'Wyjątek / pierwsza ramka', 'Wersja', ['Raporty', 'num'],
        ['Urządzenia', 'num'], 'Pierwszy raz'], groups.map(g => el('tr', {class: 'clickable', onclick: () => {
            crashSelection = {fingerprint: g.fingerprint, versionCode: g.versionCode,
                title: (CRASH_KINDS[g.kind] || g.kind) + ' · ' + (g.exceptionClass || g.topFrame || short(g.fingerprint))
                    + ' · ' + crashVersion(g)};
            loadCrashReports().then(() => document.getElementById('crashes-reports-panel')
                .scrollIntoView({behavior: 'smooth', block: 'start'}));
        }},
        el('td', {class: 'nowrap'}, date(g.lastReceivedAt)), el('td', {}, crashKind(g.kind)),
        el('td', {class: 'wrap'}, crashWhat(g)), el('td', {class: 'nowrap'}, crashVersion(g)),
        el('td', {class: 'num'}, g.reports), el('td', {class: 'num'}, g.devices),
        el('td', {class: 'nowrap'}, date(g.firstReceivedAt)))),
        'Brak awarii w tym okresie.');
    await loadCrashReports();
}

async function loadCrashReports() {
    const panel = document.getElementById('crashes-reports-panel');
    if (!crashSelection) {
        panel.classList.add('hidden');
        return;
    }
    const s = crashSelection;
    const query = s.fingerprint ? 'fingerprint=' + s.fingerprint + '&versionCode=' + s.versionCode
        : s.householdId ? 'householdId=' + s.householdId : 'deviceId=' + s.deviceId;
    const reports = await api('/crash-reports?limit=500&' + query);
    document.getElementById('crashes-reports-title').textContent = s.fingerprint ? s.title
        : s.householdId ? 'Raporty domu ' + householdName(s.householdId) + ' (wszystkie wersje)'
        : 'Raporty urządzenia ' + short(s.deviceId) + ' (wszystkie wersje)';
    // deletion on request: only for one household or one device, never a whole group
    const remove = document.getElementById('crashes-delete');
    remove.classList.toggle('hidden', !!s.fingerprint || reports.length === 0);
    table('crashes-reports', ['Otrzymany', 'Rodzaj', 'Wyjątek / pierwsza ramka', 'Wersja', 'Android', 'Urządzenie', 'Dom'],
        reports.map(r => el('tr', {class: 'clickable', onclick: () => showCrash(r.id)},
            el('td', {class: 'nowrap'}, date(r.receivedAt)), el('td', {}, crashKind(r.kind)),
            el('td', {class: 'wrap'}, crashWhat(r)), el('td', {class: 'nowrap'}, crashVersion(r)),
            el('td', {class: 'nowrap'}, 'API ' + r.androidSdk),
            el('td', {class: 'nowrap'}, r.deviceManufacturer + ' ' + r.deviceModel
                + (r.deviceId ? ' · ' + short(r.deviceId) : '')),
            el('td', {class: 'nowrap'}, r.householdId ? householdName(r.householdId) : el('span', {class: 'muted'}, 'bez logowania')))),
        'Brak raportów.');
    panel.classList.remove('hidden');
}

function copyButton(text, label = 'Kopiuj') {
    return el('button', {class: 'secondary', onclick: async () => {
        await run(() => navigator.clipboard.writeText(text), 'Skopiowano.');
    }}, label);
}

async function showCrash(id) {
    const d = await run(() => api('/crash-reports/' + id));
    const r = d.summary;
    const c = d.context || {};
    const recipeLink = c.recipeId && UUID_PATTERN.test(c.recipeId) && r.householdId
        ? el('button', {class: 'secondary', onclick: async () => {
            // only a recipe of the reporting device's household: the id came from the phone
            const detail = await run(() => api('/recipes/' + c.recipeId));
            if (detail.recipe.householdId !== r.householdId) {
                toast('Przepis należy do innego domu niż urządzenie z raportu.', true);
                return;
            }
            showRecipe(c.recipeId);
        }}, 'Pokaż przepis') : null;
    const item = (label, value) => value === null || value === undefined || value === '' ? null
        : [el('dt', {}, label), el('dd', {}, value)];
    document.getElementById('crash-title').textContent = (CRASH_KINDS[r.kind] || r.kind)
        + (r.exceptionClass ? ' · ' + r.exceptionClass : '');
    document.getElementById('crash-body').replaceChildren(el('div', {},
        el('dl', {},
            item('Wystąpił', date(r.occurredAt) + ' (otrzymany ' + date(r.receivedAt) + ')'),
            item('Wersja', crashVersion(r)),
            item('Urządzenie', r.deviceManufacturer + ' ' + r.deviceModel + ', Android API ' + r.androidSdk
                + (d.appLanguage ? ', język ' + d.appLanguage : '')),
            item('Konto', r.householdId ? householdName(r.householdId) + ' · urządzenie ' + r.deviceId : 'bez logowania'),
            item('Na ekranie', d.foreground === null ? null : d.foreground ? 'tak' : 'nie'),
            item('Wątek', d.thread),
            item('Opis zamknięcia', d.exitDescription),
            item('Ekran', c.screen),
            item('Przepis', c.recipeId ? [c.recipeId, ' ', recipeLink] : null),
            item('Grupa', r.fingerprint),
            item('Id raportu', r.id)),
        c.captures && c.captures.length ? [el('h3', {}, 'Przechwycenia w toku'),
            el('div', {class: 'table-wrap'}, el('table', {}, el('thead', {}, el('tr', {},
                ['Zrzut', 'Źródło', 'Adres', 'Plik', 'Etap'].map(h => el('th', {}, h)))),
                el('tbody', {}, c.captures.map(x => el('tr', {},
                    el('td', {class: 'nowrap'}, x.captureId || '–'), el('td', {}, x.sourceType || '–'),
                    // plain text: never a link, it came from an unauthenticated endpoint
                    el('td', {class: 'wrap'}, x.sourceUrl || '–'),
                    el('td', {class: 'nowrap'}, [x.sourceMimeType, x.sourceSize ? bytes(x.sourceSize) : null]
                        .filter(Boolean).join(', ') || '–'),
                    el('td', {}, x.stage || '–'))))))] : null,
        d.stackTrace ? [el('h3', {}, 'Ślad stosu', copyButton(d.stackTrace)), el('pre', {}, d.stackTrace)] : null,
        d.anrTrace ? [el('h3', {}, 'Zrzut zawieszenia (ANR)', copyButton(d.anrTrace)), el('pre', {}, d.anrTrace)] : null,
        d.nativeTombstone ? [el('h3', {}, 'Tombstone (' + (d.nativeTombstone.startsWith('H4sI') ? 'gzip + ' : '')
            + 'base64, ' + bytes(d.nativeTombstone.length * 3 / 4) + ')',
            copyButton(d.nativeTombstone, 'Kopiuj base64')),
            el('p', {class: 'muted'}, 'Odczyt: retrace-crash.sh --tombstone <plik z base64>.')] : null));
    document.getElementById('crash-dialog').showModal();
}

async function deleteCrashReports() {
    const s = crashSelection;
    if (!s || s.fingerprint) return;
    const who = s.householdId ? 'domu ' + householdName(s.householdId) : 'urządzenia ' + s.deviceId;
    if (!confirm('Usunąć wszystkie raporty o awariach ' + who + '? Tego nie da się cofnąć.')) return;
    const result = await run(() => api('/crash-reports?' + (s.householdId ? 'householdId=' + s.householdId
        : 'deviceId=' + s.deviceId), {method: 'DELETE'}));
    toast('Usunięto raportów: ' + result.deleted + '.');
    await refresh('crashes');
}

// --- feedback (docs/feedback.md in the meta-repo): text from users, always inserted as text, never as HTML ---

const FEEDBACK_STATUS = {new: 'nowa', read: 'przeczytana', done: 'załatwiona'};

async function loadFeedbackCount() {
    const counts = await api('/feedback/counts');
    const badge = document.getElementById('feedback-new');
    badge.textContent = counts.newCount;
    badge.classList.toggle('hidden', !counts.newCount);
}

async function loadFeedback() {
    const status = document.getElementById('feedback-status').value;
    const household = document.querySelector('.household-filter[data-for=feedback]').value;
    const query = new URLSearchParams({limit: 500});
    if (status) query.set('status', status);
    if (household) query.set('householdId', household);
    const items = await api('/feedback?' + query);
    document.getElementById('feedback-delete-household').classList.toggle('hidden', !household);
    const list = document.getElementById('feedback-list');
    if (items.length === 0) {
        list.replaceChildren(el('p', {class: 'muted'}, 'Brak opinii.'));
    } else {
        list.replaceChildren(...items.map(feedbackItem));
    }
    await loadFeedbackCount();
}

function feedbackItem(f) {
    const note = el('textarea', {placeholder: 'Notatka (widzi tylko admin)', rows: 1}, f.adminNote || '');
    const update = (body, message) => run(() => api('/feedback/' + f.id, {method: 'PATCH', body}), message)
        .then(() => refresh('feedback'));
    const source = f.source === 'voice'
        ? el('span', {class: 'badge', title: 'Nagrana i zamieniona na tekst'},
            '🎤 głos' + (f.audioSeconds !== null ? ' · ' + Math.round(f.audioSeconds) + ' s' : ''))
        : el('span', {class: 'badge'}, '⌨ tekst');
    const version = f.appVersion ? f.appVersion + (f.versionCode !== null ? ' (' + f.versionCode + ')' : '')
        + (f.buildType && f.buildType !== 'release' ? ' · ' + f.buildType : '') : null;
    return el('div', {class: 'panel feedback-item'},
        el('div', {class: 'meta'},
            el('strong', {}, date(f.createdAt)), source,
            el('span', {class: 'badge' + (f.status === 'new' ? ' warn' : '')}, FEEDBACK_STATUS[f.status] || f.status),
            el('span', {}, (f.householdName || short(f.householdId)) + ' · ' + (f.personName || DELETED_ACCOUNT)
                + (f.deviceName ? ' · ' + f.deviceName : '')),
            version ? el('span', {}, 'wersja ' + version) : null,
            f.language ? el('span', {}, 'język ' + f.language) : null,
            f.origin ? el('span', {}, f.origin === 'menu' ? 'z menu' : 'z ustawień') : null),
        el('div', {class: 'text'}, f.text),
        note,
        el('div', {class: 'actions'},
            f.status !== 'read' ? el('button', {class: 'secondary', onclick: () => update({status: 'read'}, 'Oznaczono jako przeczytaną.')}, 'Przeczytana') : null,
            f.status !== 'done' ? el('button', {onclick: () => update({status: 'done'}, 'Oznaczono jako załatwioną.')}, 'Załatwiona') : null,
            f.status !== 'new' ? el('button', {class: 'secondary', onclick: () => update({status: 'new'}, 'Oznaczono jako nową.')}, 'Jako nowa') : null,
            el('button', {class: 'secondary', onclick: () => update({adminNote: note.value}, 'Notatka zapisana.')}, 'Zapisz notatkę'),
            copyButton(f.text, 'Kopiuj tekst'),
            el('button', {class: 'danger', onclick: async () => {
                if (!confirm('Usunąć tę opinię na stałe?')) return;
                await run(() => api('/feedback/' + f.id, {method: 'DELETE'}), 'Opinia usunięta.');
                await refresh('feedback');
            }}, 'Usuń')));
}

// --- tabs ---

const loaders = {
    overview: loadOverview,
    households: async () => { await loadHouseholds(); renderHouseholds(); },
    plans: loadPlans,
    persons: loadPersons,
    devices: loadDevices,
    recipes: loadRecipes,
    captures: loadCaptures,
    costs: loadCosts,
    dishes: loadDishes,
    crashes: loadCrashes,
    feedback: loadFeedback,
    backups: loadBackups,
};

async function refresh(tab) {
    try {
        await loaders[tab]();
    } catch (e) {
        toast(e.message, true);
    }
}

function show(tab) {
    for (const button of document.querySelectorAll('#tabs button')) button.classList.toggle('active', button.dataset.tab === tab);
    for (const section of document.querySelectorAll('.tab')) section.classList.toggle('hidden', section.id !== tab);
    history.replaceState(null, '', '#' + tab);
    refresh(tab);
}

document.getElementById('tabs').addEventListener('click', e => {
    if (e.target.dataset.tab) show(e.target.dataset.tab);
});
window.addEventListener('hashchange', () => {
    const tab = location.hash.slice(1);
    if (loaders[tab] && document.getElementById(tab).classList.contains('hidden')) show(tab);
});
for (const select of document.querySelectorAll('.household-filter')) {
    select.addEventListener('change', () => refresh(select.dataset.for));
}
document.getElementById('persons-deleted').addEventListener('change', () => refresh('persons'));
document.getElementById('dishes-status').addEventListener('change', () => refresh('dishes'));
document.getElementById('dishes-resume').addEventListener('click', async () => {
    await run(() => api('/dish-images/resume', {method: 'POST'}), 'Wznowiono generowanie.');
    await refresh('dishes');
});
document.getElementById('email-login-switch').addEventListener('change', async e => {
    const disabled = e.target.checked;
    if (disabled && !confirm('Wyłączyć logowanie kodem z maila dla wszystkich? Google i kody dołączenia działają dalej.')) {
        e.target.checked = false;
        return;
    }
    await run(() => api('/login-settings', {method: 'PATCH', body: {emailLoginDisabled: disabled}}),
        disabled ? 'Logowanie kodem z maila wyłączone.' : 'Logowanie kodem z maila włączone.');
    await refresh('overview');
});
document.getElementById('review-login-switch').addEventListener('change', async e => {
    const enabled = e.target.checked;
    await run(() => api('/login-settings', {method: 'PATCH', body: {reviewLoginEnabled: enabled}}),
        enabled ? 'Logowanie recenzentów włączone.' : 'Logowanie recenzentów wyłączone.');
    await refresh('overview');
});
document.getElementById('social-media-switch').addEventListener('change', async e => {
    const disabled = e.target.checked;
    if (disabled && !confirm('Wyłączyć pobieranie dźwięku i napisów filmów we wszystkich aplikacjach? Zostanie sam opis posta.')) {
        e.target.checked = false;
        return;
    }
    await run(() => api('/client-settings', {method: 'PATCH', body: {socialVideoMediaDisabled: disabled}}),
        disabled ? 'Dźwięk i napisy filmów wyłączone.' : 'Dźwięk i napisy filmów włączone.');
    await refresh('overview');
});
document.getElementById('crash-reports-switch').addEventListener('change', async e => {
    const disabled = e.target.checked;
    await run(() => api('/client-settings', {method: 'PATCH', body: {crashReportsDisabled: disabled}}),
        disabled ? 'Raporty o awariach wyłączone.' : 'Raporty o awariach włączone.');
    await refresh('overview');
});
document.getElementById('feedback-switch').addEventListener('change', async e => {
    const enabled = e.target.checked;
    await run(() => api('/client-settings', {method: 'PATCH', body: {feedbackEnabled: enabled}}),
        enabled ? 'Opinie z aplikacji włączone.' : 'Opinie z aplikacji wyłączone.');
    await refresh('overview');
});
document.getElementById('feedback-status').addEventListener('change', () => refresh('feedback'));
document.getElementById('feedback-delete-household').addEventListener('click', async () => {
    const household = document.querySelector('.household-filter[data-for=feedback]').value;
    if (!household || !confirm('Usunąć wszystkie opinie domu „' + householdName(household) + '” na stałe?')) return;
    const result = await run(() => api('/feedback?householdId=' + household, {method: 'DELETE'}));
    toast('Usunięto opinie: ' + result.deleted + '.');
    await refresh('feedback');
});
document.getElementById('crashes-days').addEventListener('change', () => refresh('crashes'));
document.getElementById('crashes-build').addEventListener('change', () => refresh('crashes'));
document.getElementById('crashes-device').addEventListener('change', () => {
    crashSelection = null;
    refresh('crashes');
});
document.querySelector('.household-filter[data-for=crashes]').addEventListener('change', () => { crashSelection = null; });
document.getElementById('crashes-reports-close').addEventListener('click', () => {
    crashSelection = null;
    document.querySelector('.household-filter[data-for=crashes]').value = '';
    document.getElementById('crashes-device').value = '';
    document.getElementById('crashes-reports-panel').classList.add('hidden');
});
document.getElementById('crashes-delete').addEventListener('click', deleteCrashReports);
document.querySelector('#crash-dialog [data-close]').addEventListener('click', () => document.getElementById('crash-dialog').close());
document.getElementById('devices-revoked').addEventListener('change', () => refresh('devices'));
document.getElementById('recipes-deleted').addEventListener('change', () => refresh('recipes'));
let searchTimer;
document.getElementById('recipes-q').addEventListener('input', () => {
    clearTimeout(searchTimer);
    searchTimer = setTimeout(() => refresh('recipes'), 300);
});
document.getElementById('captures-status').addEventListener('change', () => refresh('captures'));
document.getElementById('captures-reread').addEventListener('click', reread);
document.getElementById('costs-months').addEventListener('change', () => refresh('costs'));
document.querySelector('#recipe-dialog [data-close]').addEventListener('click', () => document.getElementById('recipe-dialog').close());
document.querySelector('#limits-dialog [data-close]').addEventListener('click', () => document.getElementById('limits-dialog').close());

document.getElementById('api-key-check').addEventListener('click', async e => {
    e.target.disabled = true;
    try {
        const result = await run(() => api('/api-key-check', {method: 'POST'}));
        toast(result.success ? 'Klucz API działa.' : 'Klucz API nie działa: ' + result.errorType, !result.success);
        await refresh('overview');
    } finally {
        e.target.disabled = false;
    }
});

document.getElementById('enroll-form').addEventListener('submit', async e => {
    e.preventDefault();
    const form = new FormData(e.target);
    const result = await run(() => api('/enrollments', {method: 'POST', body: Object.fromEntries(form)}));
    const box = document.getElementById('enroll-result');
    box.textContent = 'Token urządzenia (pokazany tylko teraz): ' + result.token;
    box.classList.remove('hidden');
    e.target.reset();
    await refresh('persons');
});


document.getElementById('household-form').addEventListener('submit', async e => {
    e.preventDefault();
    const form = new FormData(e.target);
    const body = {name: form.get('name').trim()};
    await run(() => api('/households', {method: 'POST', body}), 'Utworzono dom „' + body.name + '”. Teraz utwórz zaproszenie.');
    e.target.reset();
    await refresh('households');
});

document.getElementById('backup-form').addEventListener('submit', async e => {
    e.preventDefault();
    const label = new FormData(e.target).get('label').trim();
    const button = e.target.querySelector('button');
    button.disabled = true;
    button.textContent = 'Tworzę kopię…';
    try {
        await run(() => api('/backups', {method: 'POST', body: label ? {label} : {}}), 'Kopia utworzona.');
        e.target.reset();
        await refresh('backups');
    } finally {
        button.disabled = false;
        button.textContent = 'Utwórz kopię teraz';
    }
});

(async () => {
    await refresh('households');
    const initial = location.hash.slice(1);
    show(loaders[initial] ? initial : 'overview');
})();
