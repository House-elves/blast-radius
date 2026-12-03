// The Blast radius elf's tab on Elf Desk, and its dashboard card: a report for each open PR in your repos, read at
// night, one PR at a time. Each says where the PR lands, who calls the methods it changes, and what's new in the OSV
// advisories on its dependencies. Post puts it on the PR as a comment, after you confirm in the desk's bar (or the elf
// posts it by itself when Auto-post is on). It reads reports/ and state/night.json.
import {
    LitElement, html, css, shared, markdown, markdownStyles, spinner, ago, count, settingsButton, Ticking, elf,
} from '/elf-kit/1/kit.js';

const FIELDS = ['repo', 'number', 'title', 'url', 'author', 'at', 'sha', 'tier', 'score', 'why', 'category', 'summary',
    'aiTier', 'countedTier', 'newAdvisories', 'posted', 'skippedSha', 'failedSha', 'error'];
const TIERS = { high: 0, medium: 1, low: 2 };
const FILTERS = [
    { id: 'post', label: 'To post' },
    { id: 'high', label: 'High' },
    { id: 'all', label: 'All' },
    { id: 'posted', label: 'Posted' },
    { id: 'skipped', label: 'Skipped' },
];

async function load() {
    const files = (await elf.list('reports')).map(f => f.name).filter(n => n.endsWith('.json'));
    const heads = files.length ? await elf.read('reports', files, FIELDS) : {};
    const reports = Object.entries(heads).map(([file, r]) => ({ ...r, file })).filter(r => r.repo && r.number);
    reports.sort((a, b) => (TIERS[a.tier] ?? 3) - (TIERS[b.tier] ?? 3) || (b.score ?? 0) - (a.score ?? 0)
        || String(b.at).localeCompare(String(a.at)));
    return { reports, night: await elf.readJson('state', 'night.json') };
}

/** Where a report stands with its PR's comment. */
function status(r) {
    if (!r.sha) return 'failed';
    if (r.posted?.sha === r.sha) return 'posted';
    if (r.skippedSha === r.sha) return 'skipped';
    return r.posted ? 'stale' : 'new';
}

function webUrl(url) {
    try {
        const u = new URL(url);
        return u.protocol === 'https:' && u.hostname === 'github.com' ? u.href : null;
    } catch {
        return null;
    }
}

function tierChip(r) {
    if (!r.tier) return '';
    const cls = { high: 'bad', medium: 'warn', low: 'ok' }[r.tier];
    return html`<span class="chip ${cls}" title=${(r.why ?? []).join(', ')}>${r.tier}</span>`;
}

class BlastRadiusTab extends LitElement {

    static properties = {
        _data: { state: true },
        _state: { state: true },
        _values: { state: true },
        _loading: { state: true },
        _error: { state: true },
        _filter: { state: true },
        _open: { state: true },
        _md: { state: true },
        _doing: { state: true },
        _rowError: { state: true },
    };

    static styles = [shared, markdownStyles, css`
        .page { display: grid; gap: 24px; }
        h1 { font-size: 34px; line-height: 1.15; font-weight: 600; letter-spacing: -0.022em; }
        .sub { margin: 6px 0 0; color: var(--muted); font-size: 14px; }
        .bar { display: flex; flex-wrap: wrap; align-items: center; gap: 10px 14px; }
        .filters { display: flex; flex-wrap: wrap; gap: 6px; }
        .filters button[aria-pressed="true"] { background: var(--ink); color: var(--surface); border-color: var(--ink); }
        pre {
            margin: 0; padding: 12px 14px; border-radius: var(--r-control); overflow-x: auto;
            background: var(--log-bg); color: var(--log-ink); font: 12.5px/1.5 var(--font-code); white-space: pre-wrap;
        }
        ul { list-style: none; margin: 0; padding: 4px 0; }
        li { padding: 12px 18px; display: grid; gap: 6px; }
        li + li { border-top: 1px solid var(--line); }
        .head { display: grid; grid-template-columns: minmax(0, 1fr) auto; gap: 4px 14px; align-items: start; }
        .main { min-width: 0; display: grid; gap: 5px; }
        .title { color: var(--ink); font-weight: 500; text-decoration: none; overflow-wrap: anywhere; }
        .title:hover { text-decoration: underline; }
        .meta { display: flex; flex-wrap: wrap; align-items: center; gap: 4px 12px; font-size: 13px; color: var(--muted); }
        .why { font-size: 13.5px; color: var(--ink); }
        .acts { display: flex; flex-wrap: wrap; gap: 8px; justify-content: flex-end; align-items: center; }
        .report { border: 1px solid var(--line); border-radius: var(--r-panel); padding: 12px 16px; background: var(--surface); overflow-x: auto; }
        .empty { color: var(--muted); padding: 16px 18px; margin: 0; font-size: 14px; }
        .notice { padding: 18px 20px; display: grid; gap: 8px; max-width: 46rem; }
        .notice p { margin: 0; }
        .row-error { margin: 0; font-size: 13.5px; }
        @media (max-width: 600px) {
            h1 { font-size: 26px; }
            .head { grid-template-columns: minmax(0, 1fr); }
            .acts { justify-content: flex-start; }
        }
    `];

    constructor() {
        super();
        new Ticking(this);
        this._loading = true;
        this._filter = elf.store.get('filter') ?? 'post';
        this._doing = null;
    }

    connectedCallback() {
        super.connectedCallback();
        this._load();
        this._off = elf.onChange(() => this._load());
    }

    disconnectedCallback() {
        this._off?.();
        super.disconnectedCallback();
    }

    async _load() {
        try {
            [this._data, this._state, this._values] = await Promise.all([load(), elf.state(), elf.values()]);
            this._error = null;
            if (this._open) this._readReport(this._open, false);
        } catch (e) {
            this._error = `Couldn't load the reports: ${e.message}`;
        } finally {
            this._loading = false;
        }
    }

    _shown() {
        const all = this._data?.reports ?? [];
        switch (this._filter) {
            case 'post': return all.filter(r => ['new', 'stale'].includes(status(r)));
            case 'high': return all.filter(r => r.tier === 'high');
            case 'posted': return all.filter(r => status(r) === 'posted');
            case 'skipped': return all.filter(r => status(r) === 'skipped');
            default: return all;
        }
    }

    async _toggle(r) {
        if (this._open === r.file) {
            this._open = null;
            return;
        }
        this._open = r.file;
        this._md = null;
        await this._readReport(r.file, true);
    }

    async _readReport(file, fresh) {
        try {
            const full = await elf.readJson('reports', file);
            if (this._open === file) this._md = full?.markdown ?? '';
        } catch (e) {
            if (fresh) this._rowError = { file, text: e.message };
        }
    }

    async _act(r, action) {
        this._doing = `${r.file} ${action}`;
        this._rowError = null;
        try {
            await elf.act(action, { repo: r.repo, number: r.number, sha: r.sha });
            await this._load();
        } catch (e) {
            if (!e.cancelled) this._rowError = { file: r.file, text: e.message };
        } finally {
            this._doing = null;
        }
    }

    async _again(r) {
        this._doing = `${r.file} again`;
        this._rowError = null;
        try {
            const [owner, name] = r.repo.split('/');
            this._state = await elf.run('one', { pr: `${owner}:${name}:${r.number}` });
        } catch (e) {
            this._rowError = { file: r.file, text: e.message };
        } finally {
            this._doing = null;
        }
    }

    _setFilter(id) {
        this._filter = id;
        elf.store.set('filter', id);
    }

    render() {
        const d = this._data, n = d?.night;
        const auto = this._values?.AUTO_POST === 'true';
        return html`
            <div class="page">
                <div class="page-top"><div>
                    <h1>Blast radius</h1>
                    <p class="sub">${d ? html`${count(d.reports.length, 'report')} on the open PRs in ${(n?.repos ?? []).join(', ') || 'your repos'}.
                        ${n ? html`Last read ${ago(n.at)}: ${n.read} read${n.failed ? `, ${n.failed} failed` : ''}${n.left ? `, ${n.left} left for the next night` : ''}.` : ''}
                        ${auto ? 'Auto-post is on: it posts each report by itself.' : 'Each report waits for your Post.'}` : ''}</p>
                </div>${settingsButton(null, 'Blast radius settings')}</div>
                <elf-run-bar command="night" label="Read PRs now"></elf-run-bar>
                ${this._error ? html`<p class="error" role="alert">${this._error}</p>` : ''}
                ${(n?.errors ?? []).map(e => html`<p class="error">Couldn't read ${e}</p>`)}
                ${this._loading && !d ? html`<div class="panel skeleton" style="height:120px" aria-busy="true"></div>`
                    : d?.reports.length ? this._list() : this._empty()}
            </div>`;
    }

    _empty() {
        return html`<div class="panel notice"><p>No reports yet. It reads your repos' open PRs at night, one at a time.
            Add the repos in Settings, then Read PRs now to start.</p></div>`;
    }

    _list() {
        const shown = this._shown();
        return html`
            <div class="filters" role="group" aria-label="Show">
                ${FILTERS.map(f => html`<button class="sm" aria-pressed=${this._filter === f.id ? 'true' : 'false'}
                    @click=${() => this._setFilter(f.id)}>${f.label}</button>`)}
            </div>
            <div class="panel">${shown.length ? html`<ul>${shown.map(r => this._row(r))}</ul>`
                : html`<p class="empty">${this._filter === 'post' ? 'Nothing waiting to be posted.' : 'None.'}</p>`}</div>`;
    }

    _row(r) {
        const st = status(r);
        const open = this._open === r.file;
        const busy = what => this._doing === `${r.file} ${what}` ? spinner : '';
        const url = webUrl(r.url);
        const posted = webUrl(r.posted?.url);
        return html`<li>
            <div class="head">
                <div class="main">
                    <a class="title" href=${url ?? '#'} target="_blank" rel="noopener">${r.title}</a>
                    <div class="meta">
                        ${tierChip(r)}
                        ${r.category ? html`<span class="chip">${r.category}</span>` : ''}
                        ${r.aiTier ? html`<span class="chip" title="Enhance with AI: the coding agent read rgctl's findings and the code">${
                            r.countedTier && r.countedTier !== r.aiTier ? `AI ${TIERS[r.aiTier] < TIERS[r.countedTier] ? 'raised' : 'lowered'} it from ${r.countedTier}` : 'Enhanced with AI'}</span>` : ''}
                        ${r.newAdvisories ? html`<span class="chip bad">${count(r.newAdvisories, 'new advisory', 'new advisories')}</span>` : ''}
                        <span>${r.repo} #${r.number}${r.author ? html` by ${r.author}` : ''}</span>
                        <span>read ${ago(r.at)}</span>
                        ${st === 'posted' ? html`<a href=${posted ?? url} target="_blank" rel="noopener">Posted ${ago(r.posted.at)}</a>`
                            : st === 'stale' ? html`<span title="The posted comment is for an older commit">Posted for an older commit</span>`
                            : st === 'skipped' ? html`<span>Skipped</span>` : ''}
                    </div>
                    ${r.summary ? html`<div class="why">${r.summary}</div>` : ''}
                    ${r.why?.length ? html`<div class="meta">${r.why.join(' · ')}</div>` : ''}
                    ${r.error ? html`<p class="error row-error">Couldn't read its newest commit: ${r.error}</p>` : ''}
                </div>
                <div class="acts">
                    ${r.sha ? html`<button class="sm quiet" aria-expanded=${open ? 'true' : 'false'} @click=${() => this._toggle(r)}>
                        ${open ? 'Hide report' : 'Show report'}</button>` : ''}
                    ${r.sha && st !== 'posted' ? html`<button class="sm primary" ?disabled=${this._doing !== null}
                        title=${st === 'stale' ? 'Edits the comment it posted before' : 'Posts it as a comment on the PR, as you'}
                        @click=${() => this._act(r, 'post')}>${busy('post')}${st === 'stale' ? 'Update comment' : 'Post comment'}</button>` : ''}
                    ${r.sha && (st === 'new' || st === 'stale') ? html`<button class="sm quiet" ?disabled=${this._doing !== null}
                        title="Leave this one: it comes back when the PR gets a new commit" @click=${() => this._act(r, 'skip')}>${busy('skip')}Skip</button>` : ''}
                    ${st === 'skipped' ? html`<button class="sm quiet" ?disabled=${this._doing !== null}
                        @click=${() => this._act(r, 'unskip')}>${busy('unskip')}Back to post</button>` : ''}
                    <button class="sm quiet" ?disabled=${this._doing !== null || !!this._state?.running?.one}
                        title="Reads the PR again now, at its newest commit" @click=${() => this._again(r)}>${busy('again')}Read again</button>
                </div>
            </div>
            ${this._rowError?.file === r.file ? html`<p class="error row-error" role="alert">${this._rowError.text}</p>` : ''}
            ${open ? html`<div class="report md">${this._md == null ? spinner : markdown(this._md)}</div>` : ''}
        </li>`;
    }
}

class BlastRadiusCard extends LitElement {

    static properties = { _data: { state: true }, _state: { state: true }, _loaded: { state: true } };

    static styles = [shared, css`.say { margin: 0; } .meta { display: flex; gap: 10px; font-size: 13px; color: var(--muted); }`];

    connectedCallback() {
        super.connectedCallback();
        this._load();
        this._off = elf.onChange(() => this._load());
    }

    disconnectedCallback() {
        this._off?.();
        super.disconnectedCallback();
    }

    async _load() {
        try {
            [this._data, this._state] = await Promise.all([load(), elf.state()]);
        } catch {
            this._data = null;
        }
        this._loaded = true;
        const waiting = (this._data?.reports ?? []).filter(r => ['new', 'stale'].includes(status(r)));
        elf.card({ attention: waiting.some(r => r.tier === 'high' || r.newAdvisories) });
    }

    render() {
        if (!this._loaded) return html`<div class="skeleton" style="height:18px"></div>`;
        const all = this._data?.reports ?? [];
        const waiting = all.filter(r => ['new', 'stale'].includes(status(r)));
        const high = waiting.filter(r => r.tier === 'high').length;
        const say = !all.length ? 'No reports yet: it reads your repos\' PRs at night.'
            : html`<a href="#">${count(all.length, 'PR report')}</a>${waiting.length ? `, ${waiting.length} to post` : ''}${high ? `, ${high} high` : ''}.`;
        const night = this._data?.night;
        return html`<p class="say">${say}</p>
            <div class="meta">${night ? html`<span>Read ${ago(night.at)}</span>` : ''}${this._state?.running?.night
                ? html`<span role="status">${spinner}Reading</span>` : ''}</div>`;
    }
}

customElements.define('blast-radius-tab', BlastRadiusTab);
customElements.define('blast-radius-card', BlastRadiusCard);
document.body.append(document.createElement(elf.view === 'card' ? 'blast-radius-card' : 'blast-radius-tab'));
