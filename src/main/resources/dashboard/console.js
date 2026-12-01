"use strict";

const byId = id => document.getElementById(id);
const content = byId("content");
const search = byId("search-input");
const filter = byId("filter-input");
const nav = [...document.querySelectorAll("nav [data-view]")];
const titles = {
    overview: "Overview", players: "Players", profiles: "Profiles", ranked: "Ranked", servers: "Servers", redis: "Redis",
    gameplay: "Gameplay", data: "Data", operations: "Operations", settings: "Settings", search: "Search results",
};
const statuses = {
    Online: "good", Connected: "good", Running: "good", Stale: "warn", Connecting: "warn",
    "Recovery mode": "warn", Unavailable: "bad",
};
const redisFields = [
    ["redis_version", "Version"], ["redis_mode", "Mode"], ["role", "Replication role"],
    ["uptime_in_seconds", "Uptime"], ["connected_clients", "Connected clients"],
    ["blocked_clients", "Blocked clients"], ["used_memory", "Used memory"], ["maxmemory", "Memory limit"],
    ["instantaneous_ops_per_sec", "Commands per second"], ["total_connections_received", "Connections received"],
    ["keyspace_hits", "Keyspace hits"], ["keyspace_misses", "Keyspace misses"], ["evicted_keys", "Evicted keys"],
];

let data;
let activeView;
let selection = "";
let playerSource = "local";
let playerSelection = "";
let loading = false;
let reloading = false;
let announcing = false;
let draft = "";
const peerReports = new Map();
const requests = new Set();
const tableOrder = new Map();
const themePreference = window.matchMedia?.("(prefers-color-scheme: dark)");
let theme = preference("theme", "system");
let interval = preference("refresh", "5");
let refreshTimer;
let pluginData;
let pluginDataLoading = false;
let dataOperation = false;
let selectedData = "";
let selectedVersion = "";
let editedFields = {};
const versionedApi = "/api/v1";
let directoryQuery = "";
let directory;
let findingDirectory = false;
let directoryVersion = 0;
let selectedProfile;
let profile;
let profileMatches = [];
let ranking;
let selectedMatch;
let matchDetails;

function preference(key, fallback) {
    try { return localStorage.getItem("vise.console." + key) ?? fallback; }
    catch { return fallback; }
}

function setPreference(key, value) {
    try { localStorage.setItem("vise.console." + key, value); } catch { /* Browser storage is optional. */ }
}

function applyPreferences() {
    document.documentElement.dataset.theme = theme === "dark" || (theme === "system" && themePreference?.matches)
        ? "dark" : "light";
    clearInterval(refreshTimer);
    if (["5", "15", "30"].includes(interval)) {
        refreshTimer = setInterval(() => { if (!document.hidden) refresh(); }, Number(interval) * 1000);
    }
}

function el(tag, className, ...children) {
    const node = document.createElement(tag);
    if (className) node.className = className;
    node.append(...children.filter(child => child !== null && child !== undefined));
    return node;
}

function button(label, action, className = "button") {
    const node = el("button", className, label);
    node.type = "button";
    node.addEventListener("click", action);
    return node;
}

function column(label, key, className, display = row => row[key] ?? "—") {
    return { label, key, className, display };
}

function time(value) {
    return value ? new Date(value).toLocaleString() : "—";
}

function quantity(value, unit = "") {
    return value == null ? "—" : Number(value).toLocaleString(undefined, { maximumFractionDigits: 1 }) + unit;
}

function bytes(value) {
    if (value == null) return "—";
    const numeric = Number(value);
    if (!Number.isFinite(numeric)) return "—";
    if (numeric >= 1024 ** 3) return quantity(numeric / 1024 ** 3, " GiB");
    if (numeric >= 1024 ** 2) return quantity(numeric / 1024 ** 2, " MiB");
    return quantity(numeric, " B");
}

function status(value) {
    const tone = Object.hasOwn(statuses, value) ? statuses[value] : "neutral";
    return el("span", "status " + tone, value);
}

function section(title, body, action) {
    return el("section", "section", el("div", "section-title", el("h2", "", title), action), body);
}

function pairs(rows) {
    const definition = el("dl", "definition");
    for (const [name, value] of rows) definition.append(el("div", "", el("dt", "", name), el("dd", "", value ?? "—")));
    return definition;
}

function metric(label, value, note) {
    return el("div", "metric", el("span", "metric-label", label), el("strong", "metric-value", value),
        el("small", "metric-note", note));
}

function matches(record, text) {
    const terms = text.trim().toLowerCase().split(/\s+/).filter(Boolean);
    const values = Object.values(record).filter(value => value != null).map(String).join(" ").toLowerCase();
    return terms.every(term => {
        const colon = term.indexOf(":");
        if (colon < 1) return values.includes(term);
        const field = term.slice(0, colon);
        return Object.hasOwn(record, field) && String(record[field] ?? "").toLowerCase().includes(term.slice(colon + 1));
    });
}

function table(title, rows, columns, empty = "No rows match.") {
    const area = el("div", "table-wrap");
    const head = el("tr");
    const tbody = el("tbody");
    const key = activeView + ":" + title;
    const preference = tableOrder.get(key);
    let sorted = columns.find(col => col.key === preference?.key);
    let order = preference?.order ?? 1;
    function populate() {
        const ordered = sorted ? [...rows].sort((a, b) => {
            const left = a[sorted.key], right = b[sorted.key];
            if (left == null) return right == null ? 0 : 1;
            if (right == null) return -1;
            return order * (typeof left === "number" && typeof right === "number" ? left - right
                : String(left).localeCompare(String(right), undefined, { numeric: true, sensitivity: "base" }));
        }) : rows;
        tbody.replaceChildren(...ordered.map(row => el("tr", "", ...columns.map(c => el("td", c.className, c.display(row))))));
    }
    for (const col of columns) {
        const header = el("th");
        header.scope = "col";
        if (sorted === col) header.setAttribute("aria-sort", order === 1 ? "ascending" : "descending");
        header.append(button(col.label, () => {
            order = sorted === col ? -order : 1;
            sorted = col;
            tableOrder.set(key, { key: col.key, order });
            for (const item of head.children) item.removeAttribute("aria-sort");
            header.setAttribute("aria-sort", order === 1 ? "ascending" : "descending");
            populate();
        }, ""));
        head.append(header);
    }
    const display = el("table", "", el("thead", "", head), tbody);
    display.setAttribute("aria-label", title);
    populate();
    area.append(rows.length ? display : el("p", "empty", empty));
    return section(title, area, el("span", "section-count", rows.length + (rows.length === 1 ? " row" : " rows")));
}

function uptime(seconds) {
    if (seconds == null) return "—";
    const hours = Math.floor(seconds / 3600);
    const minutes = Math.floor((seconds % 3600) / 60);
    return hours ? hours + " h " + minutes + " min" : minutes + " min";
}

function serverList() {
    const local = data.local;
    return [{ id: local.id, online: local.online, capacity: local.capacity, tps: local.tps,
        sampledAt: local.sampledAt, status: "Online", local: true }, ...data.servers];
}

function server(label, onClick) {
    return button(label, onClick, "link");
}

function showServer(id) {
    selection = id;
    navigate("servers");
    byId("server-detail")?.focus();
}

function overview() {
    const s = data.local;
    const mem = bytes(s.heapUsed);
    return [
        el("div", "metrics",
            metric("Players online", s.online + " / " + s.capacity, s.dueling + " in duels"),
            metric("Tick rate", quantity(s.tps, " TPS"), quantity(s.mspt, " ms per tick")),
            metric("JVM heap", mem, bytes(s.heapMax) + " limit"),
            metric("Ranked queue", quantity(s.rankedQueue), s.rankedQueue == null ? "Ranked unavailable" : "Players waiting")),
        el("div", "columns",
            section("Instance details", pairs([["Server ID", el("code", "", s.id)], ["Region", s.region],
                ["Minecraft", s.minecraftVersion], ["Vise Core", s.pluginVersion], ["Last sampled", time(s.sampledAt)]])),
            section("Services", pairs([["Redis", status(data.redis.status)], ["MySQL", status(data.mysql)],
                ["Registered peers", quantity(data.servers.filter(row => row.contact).length)],
                ["Server records", quantity(data.servers.length + 1)]]))),
        table("Worlds", s.worlds, [
            column("World", "name", "mono"), column("Environment", "environment"),
            column("Players", "players", "number"), column("Loaded chunks", "chunks", "number"),
        ], "No worlds are loaded."),
    ];
}

function playerRows() {
    return [data.local, ...peerReports.values()].flatMap(s => s.players.map(row => ({ ...row, server: s.id })));
}

function players() {
    if (!playerSource || (playerSource !== "local" && playerSource !== "*" && !peerReports.has(playerSource))) playerSource = "local";
    const choices = el("select", "button");
    choices.setAttribute("aria-label", "Player roster source");
    for (const [value, label] of [["local", data.local.id + " (local)"], ["*", "All loaded rosters"],
        ...[...peerReports.keys()].map(id => [id, id])]) {
        const option = el("option", "", label);
        option.value = value;
        choices.append(option);
    }
    choices.value = playerSource;
    choices.addEventListener("change", () => {
        playerSource = choices.value;
        playerSelection = "";
        render();
        byId("content").querySelector("select").focus();
    });
    const relevant = playerRows().filter(row => playerSource === "*" || row.server ===
        (playerSource === "local" ? data.local.id : playerSource));
    const rows = relevant.filter(row => matches(row, filter.value));
    const player = rows.find(row => row.uuid === playerSelection);
    return [
        el("div", "view-filter", el("span", "", "Roster"), choices),
        table("Current players", rows, [
            column("Player", "name", "", row => server(row.name, () => {
                playerSelection = row.uuid;
                render();
                byId("player-detail")?.focus();
            })),
            column("Server", "server", "mono"), column("World", "world", "mono"),
            column("Mode", "mode"), column("Ping", "ping", "number", row => quantity(row.ping, " ms")),
        ], relevant.length ? "No players match the filter." : "There are no players online on this roster."),
        player ? playerDetail(player) : null,
    ];
}

function playerDetail(player) {
    const node = section(player.name, pairs([["UUID", el("code", "", player.uuid)], ["Server", player.server],
        ["World", player.world], ["Game mode", player.mode], ["Ping", quantity(player.ping, " ms")]]),
        button("Open profile", () => openProfile(player.uuid)));
    node.id = "player-detail";
    node.tabIndex = -1;
    return node;
}

function profileDirectory() {
    const input = el("input");
    input.id = "profile-query";
    input.type = "search";
    input.maxLength = 36;
    input.placeholder = "Name prefix or UUID";
    input.value = directoryQuery;
    const label = el("label", "", "Player lookup");
    label.htmlFor = input.id;
    const go = el("button", "button primary", "Find players");
    go.type = "submit";
    const form = el("form", "view-filter", label, input, go);
    form.addEventListener("submit", event => {
        event.preventDefault();
        directoryQuery = input.value.trim();
        loadDirectory();
    });
    const rows = directory?.players ?? [];
    return [form,
        directory?.persistentAvailable === false ? el("p", "description storage-warning", "MySQL lookup is unavailable. Showing online players.") : null,
        table("Player directory", rows, [
            column("Player", "name", "", row => server(row.name ?? row.uuid, () => openProfile(row.uuid))),
            column("UUID", "uuid", "mono"), column("Status", "online", "", row => status(row.online ? "Online" : "Offline")),
        ], findingDirectory ? "Searching player records…" : "No matching player records."),
        directory?.next ? el("div", "view-filter", button("Load more", () => loadDirectory(directory.next))) : null,
        selectedProfile ? profileView() : null,
    ];
}

function scoreRows(rating) {
    return rating ? [["Elo", rating.elo], ["Tier", rating.tier], ["Wins", rating.wins], ["Losses", rating.losses],
        ["Placements", rating.placements + " / " + rating.placementsRequired]] : [["Rating", "Unavailable"]];
}

function profileView() {
    if (!profile) return section("Player profile", el("p", "empty", "Loading profile…"));
    const p = profile;
    const node = el("div", "", section(p.name ?? p.uuid, pairs([["UUID", el("code", "", p.uuid)],
        ["Status", status(p.online ? "Online" : "Offline")], ["World", p.online?.world], ["Ping", quantity(p.online?.ping, " ms")],
        ["Activity", p.online?.activity?.join(", ") || null], ["Friends", p.profileAvailable ? p.friends : null],
        ["Personal kits", p.profileAvailable ? p.personalKits : null], ["Death effect", p.deathEffect]]),
        button("Close profile", () => { selectedProfile = null; profile = null; render(); })),
        el("div", "columns",
            section("Progression", pairs([["Level", p.profileAvailable ? p.level : null],
                ["Experience", p.profileAvailable ? p.xp + " / " + p.xpNeeded : null],
                ["Time played", uptime(p.profileAvailable ? p.timePlayed : null)],
                ["Public stats", p.profileAvailable ? p.visibleStats ? "Visible" : "Hidden" : null]])),
            section("Overall ranked rating", pairs(scoreRows(p.rating)))),
        table("Ranked ratings by kit", Object.entries(p.kitRatings).map(([kit, row]) => ({ kit, ...row })), [
            column("Kit", "kit"), column("Elo", "elo", "number"), column("Tier", "tier"),
            column("Wins", "wins", "number"), column("Losses", "losses", "number"),
            column("Placements", "placements", "number", row => row.placements + " / " + row.placementsRequired),
        ], "No per-kit ratings on record."),
        table("Game statistics", Object.entries(p.games).map(([game, row]) => ({ game, ...row })), [
            column("Game", "game"), column("Kills", "kills", "number"), column("Deaths", "deaths", "number"),
            column("Wins", "wins", "number"), column("Win streak", "winStreak", "number"), column("Rounds", "roundsPlayed", "number"),
        ], "No game statistics on record."),
        table("Free-for-all statistics", Object.entries(p.ffa).map(([kit, row]) => ({ kit, ...row })), [
            column("Kit", "kit"), column("Kills", "kills", "number"), column("Deaths", "deaths", "number"),
            column("Win streak", "winStreak", "number"),
        ], "No FFA statistics on record."), matchTable("Player's recent ranked matches", profileMatches, p.uuid));
    node.id = "full-profile";
    node.tabIndex = -1;
    return node;
}

function matchTable(title, rows, player = null) {
    return table(title, rows, [
        column("Match", "id", "mono", row => server(row.id, () => openMatch(row.id))),
        column("Played", "startedAt", "", row => time(row.startedAt)), column("Kit", "kit"),
        column("Player 1", "player1Name"), column("Player 2", "player2Name"),
        column("Result", "winner", "", row => row.winner == null ? "Draw" : player
            ? row.winner === player ? "Win" : "Loss" : row.winner === row.player1 ? row.player1Name : row.player2Name),
        column("Elo change", "eloChange1", "number", row => player ? signed(row.player1 === player ? row.eloChange1 : row.eloChange2)
            : signed(row.eloChange1) + " / " + signed(row.eloChange2)),
    ], "No retained matches found.");
}

function signed(number) {
    return (number > 0 ? "+" : "") + number;
}

function rankedView() {
    if (!ranking) return [el("p", "empty", "Loading ranked records…")];
    const rules = ranking.rules;
    return [
        section("Ranked matchmaking", pairs([["Queue", rules.available ? "Available" : "Unavailable"],
            ["Waiting on this server", rules.waiting], ["Global matchmaking", rules.globalMatchmaking ? "Enabled" : "Disabled"],
            ["Starting Elo", rules.startingElo], ["Placement matches", rules.placementsRequired],
            ["Points per division", rules.pointsPerDivision]])),
        table("Ranked standings", ranking.standings.filter(row => matches(row, filter.value)), [
            column("Rank", "rank", "number"), column("Player", "name", "", row => server(row.name ?? row.uuid, () => openProfile(row.uuid))),
            column("Elo", "score", "number"),
        ], "No ranked standings to display."),
        matchTable("Recent ranked matches", ranking.matches.filter(row => matches(row, filter.value))),
        selectedMatch ? matchView() : null,
    ];
}

function matchView() {
    if (!matchDetails) return section("Match " + selectedMatch, el("p", "empty", "Loading match details…"));
    const { match, fighter1, fighter2, hitCount, averageReach, maximumReach, flagReason } = matchDetails;
    const fighter = (name, row) => section(name, pairs([["Damage dealt", quantity(row.damage)], ["Clicks", row.clicks],
        ["Longest combo", row.maxCombo], ["Average ping", quantity(row.averagePing, " ms")]]));
    const node = el("div", "", section("Match " + match.id, pairs([["Kit", match.kit], ["Started", time(match.startedAt)],
        ["Duration", match.endedAt > match.startedAt ? quantity((match.endedAt - match.startedAt) / 1000, " s") : null],
        ["Hits recorded", hitCount], ["Average reach", quantity(averageReach, " blocks")],
        ["Maximum reach", quantity(maximumReach, " blocks")], ["Telemetry flag", match.flagged ? flagReason ?? "Flagged" : "None"]]),
        button("Close match", () => { selectedMatch = null; matchDetails = null; render(); })),
        el("div", "columns", fighter(match.player1Name, fighter1), fighter(match.player2Name, fighter2)));
    node.id = "match-detail";
    node.tabIndex = -1;
    return node;
}

function servers() {
    const rows = serverList();
    const selected = rows.find(row => row.id === selection);
    return [
        table("Server directory", rows.filter(row => matches(row, filter.value)), [
            column("Server ID", "id", "mono", row => server(row.id + (row.local ? " (local)" : ""), () => showServer(row.id))),
            column("Status", "status", "", row => status(row.status)),
            column("Players", "online", "number", row => row.online == null ? "—" : row.online + " / " + (row.capacity ?? "—")),
            column("TPS", "tps", "number", row => quantity(row.tps)),
            column("Last sample", "sampledAt", "", row => time(row.sampledAt)),
            column("Peer contact", "contact", "", row => row.local ? "Local" : row.contact ? "Available" : "—"),
        ]),
        selected ? serverDetail(selected) : null,
    ];
}

function serverDetail(row) {
    const s = row.local ? data.local : peerReports.get(row.id);
    const running = requests.has(row.id);
    const action = row.contact ? button(running ? "Requesting…" : "Request snapshot", () => requestPeer(row.id), "button primary") : null;
    if (action) action.disabled = running;
    const body = el("div", "");
    if (s) {
        body.append(pairs([["Server name", s.name], ["Region", s.region], ["Minecraft", s.minecraftVersion],
            ["Vise Core", s.pluginVersion], ["Players", s.online + " / " + s.capacity],
            ["Tick rate", quantity(s.tps, " TPS")], ["Loaded worlds", s.worlds.length],
            ["Report sampled", time(s.sampledAt)]]));
        if (!row.local) body.append(el("div", "summary", button("View player roster", () => {
            playerSource = row.id;
            navigate("players");
        })));
    } else {
        body.append(el("p", "description", row.contact ? "Request a report to inspect this peer’s current status and player roster."
            : "This server only has heartbeat data. Snapshot requests require dashboard peer contact on both servers."));
    }
    const panel = section(row.id, body, action);
    panel.id = "server-detail";
    panel.tabIndex = -1;
    return panel;
}

function redis() {
    const r = data.redis;
    const fields = r.fields ?? {};
    const readings = redisFields.filter(([key]) => Object.hasOwn(fields, key)).map(([key, name]) => {
        let value = fields[key];
        if (key === "used_memory" || key === "maxmemory") value = key === "maxmemory" && value === "0" ? "Unlimited" : bytes(value);
        if (key === "uptime_in_seconds") value = uptime(value);
        return { name, value };
    });
    return [
        section("Connection", pairs([["State", status(r.status)], ["PING round trip", quantity(r.latency, " ms")],
            ["TLS", r.tls ? "Enabled" : "Disabled"], ["INFO access", r.info ? "Available" : "Unavailable"]])),
        table("Redis counters", readings.filter(row => matches(row, filter.value)), [
            column("Metric", "name"), column("Value", "value", "mono"),
        ], readings.length ? "No Redis counters match the filter."
            : "Redis counters are available when the configured connection can run INFO."),
    ];
}

function gameplay() {
    const s = data.local;
    const filtered = rows => rows.filter(row => matches(row, filter.value));
    return [
        el("div", "columns", table("Modules", filtered(s.modules), [
            column("Module", "name", "mono"), column("State", "status", "", row => status(row.status)),
        ]), table("Duel arenas", filtered(s.arenas), [
            column("Arena", "name"), column("Allowed kits", "kits", "number"),
        ], "No matching duel arenas.")),
        table("Duel kits", filtered(s.kits), [
            column("Kit", "name"), column("Slot", "slot", "number"),
            column("Building", "build", "", row => row.build ? "Allowed" : "Off"),
            column("Natural regeneration", "regeneration", "", row => row.regeneration ? "On" : "Off"),
        ], "No matching duel kits."),
    ];
}

function operations() {
    const action = button(reloading ? "Reloading…" : "Reload language and menus", reload, "button primary");
    action.disabled = reloading;
    const input = el("input");
    input.id = "announcement-input";
    input.maxLength = 200;
    input.required = true;
    input.value = draft;
    input.addEventListener("input", () => { draft = input.value; });
    const label = el("label", "", "Message");
    label.htmlFor = input.id;
    const send = el("button", "button primary", announcing ? "Sending…" : "Send to local players");
    send.type = "submit";
    send.disabled = announcing;
    const form = el("form", "announcement", label, input, send);
    form.addEventListener("submit", event => {
        event.preventDefault();
        if (!announcing && input.value.trim()) announce(input.value.trim());
    });
    return [
        section("In-game announcement", el("div", "", el("p", "description", data.demo
            ? "Try the announcement form with the demo roster." : "Send a plain-text message to every player currently on this instance."), form)),
        section("Interface files", el("div", "summary", el("p", "", "Apply changes from lang.yml and gui.yml on this instance.")), action),
    ];
}

function choices(label, values, selected, onChange) {
    const select = el("select");
    for (const [value, title] of values) {
        const option = el("option", "", title);
        option.value = value;
        select.append(option);
    }
    select.value = selected;
    select.addEventListener("change", () => onChange(select.value));
    return el("label", "", label, select);
}

function storagePanel() {
    if (!pluginData) return section("Plugin data storage", el("p", "empty", "Loading storage status…"));
    const state = pluginData.storage;
    const migrate = state.backend === "data.dat" ? button("Migrate to MySQL", () => changeData("migrate"), "button primary") : null;
    const backup = button("Create backup", () => changeData("backup"));
    for (const control of [migrate, backup].filter(Boolean)) control.disabled = dataOperation;
    const body = el("div", "", pairs([["Backend", state.backend], ["MySQL schema", el("code", "", state.schema)],
        ["Scope", state.shared ? "Shared" : "This server"], ["Latest backup", time(state.lastBackup)]]));
    if (state.error) body.append(el("p", "description storage-warning", state.error));
    if (state.conflicts.length) body.append(el("p", "description storage-warning", "Conflicting entries: " + state.conflicts.join(", ")));
    if (state.restartEntries.length) body.append(el("p", "description storage-warning", "Restart to apply shared changes to " + state.restartEntries.join(", ") + "."));
    if (migrate) body.append(el("p", "description", "Migration saves a backup and keeps a copy of data.dat."));
    return section("Plugin data storage", body, el("div", "section-actions", migrate, backup));
}

function settings() {
    return [
        section("Preferences", el("div", "field-grid",
            choices("Theme", [["system", "System"], ["light", "Light"], ["dark", "Dark"]], theme, value => {
                theme = value;
                setPreference("theme", value);
                applyPreferences();
            }),
            choices("Live refresh", [["5", "Every 5 seconds"], ["15", "Every 15 seconds"], ["30", "Every 30 seconds"], ["off", "Manual only"]], interval, value => {
                interval = value;
                setPreference("refresh", value);
                applyPreferences();
            }))),
        storagePanel(),
        section("Dashboard network", pairs([["Instance ID", el("code", "", data.local.id)],
            ["Peer requests", data.peerContact ? "Enabled" : "Disabled"], ["Redis", status(data.redis.status)],
            ["Snapshot source", data.demo ? "Fictional demo data" : "Live Paper server"]])),
        section("HTTPS API", el("p", "description", "Version 1 serves integration requests on the dashboard port. ",
            apiLink())),
    ];
}

function apiLink() {
    const link = el("a", "", "Browse API resources");
    link.href = versionedApi;
    return link;
}

function dataView() {
    if (!pluginData) return [el("p", "empty", "Loading editable data…")];
    const rows = pluginData.entries.filter(row => matches({ name: row.name, group: row.group, id: row.id }, filter.value));
    const selection = pluginData.entries.find(row => row.id === selectedData);
    return [table("Editable plugin data", rows, [column("Record", "name", "", row => server(row.name, () => {
        selectedData = row.id;
        selectedVersion = row.version;
        editedFields = Object.fromEntries(row.fields.map(field => [field.key, field.value]));
        render();
        byId("data-editor")?.querySelector("input, select")?.focus();
    })), column("Category", "group")], "No records match the filter."), selection ? editRecord(selection) : null];
}

function editRecord(entry) {
    const fields = el("div", "field-grid");
    for (const field of entry.fields) {
        const value = editedFields[field.key] ?? field.value;
        const input = el(field.kind === "world" ? "select" : "input");
        const isCheck = field.kind === "checkbox";
        if (field.kind === "world") {
            const worlds = pluginData.worlds.map(name => [name, name]);
            worlds.unshift(["", "Select a loaded world"]);
            if (value && !pluginData.worlds.includes(value)) worlds.push([value, value + " (unloaded)"]);
            for (const [id, text] of worlds) {
                const option = el("option", "", text);
                option.value = id;
                input.append(option);
            }
        } else {
            input.type = field.kind;
            if (field.kind === "number") input.step = "any";
        }
        if (isCheck) input.checked = value === "true";
        else { input.value = value; input.required = true; }
        input.addEventListener("input", () => { editedFields[field.key] = isCheck ? String(input.checked) : input.value; });
        fields.append(isCheck ? el("label", "check-field", input, field.label) : el("label", "", field.label, input));
    }
    const submit = el("button", "button primary", dataOperation ? "Saving…" : "Save changes");
    submit.type = "submit";
    submit.disabled = dataOperation;
    const close = button("Close", () => { selectedData = ""; editedFields = {}; render(); });
    const form = el("form", "", fields, el("div", "editor-actions section-actions", submit, close));
    form.id = "data-editor";
    form.addEventListener("submit", event => {
        event.preventDefault();
        changeData("edit", { id: entry.id, version: selectedVersion, ...editedFields });
    });
    return section(entry.name, form);
}

function searchResults() {
    const query = search.value;
    if (!query.trim()) return [el("p", "empty", "Enter a player name, world, server ID, module, kit, or arena.")];
    const found = [];
    for (const row of playerRows()) {
        if (matches({ ...row, type: "player" }, query)) found.push({ name: row.name, type: "Player", detail: row.world + " · " + row.server,
            open: () => openProfile(row.uuid) });
    }
    for (const row of serverList()) {
        if (matches({ ...row, server: row.id, type: "server" }, query)) {
            found.push({ name: row.id, type: "Server", detail: row.status, open: () => showServer(row.id) });
        }
    }
    for (const [type, rows, target, field] of [
        ["Module", data.local.modules, "gameplay", "name"], ["Kit", data.local.kits, "gameplay", "name"],
        ["Arena", data.local.arenas, "gameplay", "name"], ["World", data.local.worlds, "overview", "name"],
    ]) {
        for (const row of rows) if (matches({ ...row, type }, query)) {
            found.push({ name: row[field], type, detail: data.local.id,
                open: () => navigate(target, target === "gameplay" ? row[field] : "") });
        }
    }
    const lookup = query.trim().match(/^(?:name:|type:player name:)?([a-zA-Z0-9_]{1,16}|[0-9a-fA-F-]{36})$/)?.[1];
    return [table("Matches", found, [
        column("Name", "name", "", row => server(row.name, row.open)), column("Type", "type"), column("Details", "detail", "mono"),
    ], "No matching console rows."), lookup ? button("Search saved player profiles", () => {
        directoryQuery = lookup;
        navigate("profiles");
    }) : null];
}

const views = { overview, players, profiles: profileDirectory, ranked: rankedView, servers, redis, gameplay,
    data: dataView, operations, settings, search: searchResults };
const filterViews = new Set(["players", "ranked", "servers", "redis", "gameplay", "data"]);
const subtitles = {
    players: "Live player rosters from this instance and requested peer reports.",
    profiles: "Find online or offline players and review their saved progression and statistics.",
    ranked: "Standings, placement rules, retained matches, and match telemetry.",
    servers: "Discover server heartbeats and contact peers in the dashboard namespace.",
    redis: "Connection health and counters from the plugin’s Redis connection.",
    gameplay: "Running modules, registered duel kits, and duel arenas.",
    data: "Edit stored locations, duel rules, arena availability, and menu settings.",
    operations: "Local announcements and interface maintenance.",
    settings: "Appearance, refresh behavior, and plugin data storage.",
    search: "Search by text or fields such as type:player, world:lobby, or server:na-east.",
};

function currentView() {
    const view = location.hash.slice(1);
    return Object.hasOwn(views, view) ? view : "overview";
}

function render() {
    const view = currentView();
    if (view !== activeView) {
        activeView = view;
        for (const link of nav) {
            if (link.dataset.view === view) link.setAttribute("aria-current", "page");
            else link.removeAttribute("aria-current");
        }
    }
    byId("heading").textContent = titles[view];
    byId("filter").hidden = !filterViews.has(view);
    if (!data) return;
    byId("subtitle").textContent = view === "overview" ? data.local.name + " · " + data.local.id : subtitles[view];
    content.replaceChildren(...views[view]().filter(Boolean));
}

function navigate(view, terms = "") {
    filter.value = terms;
    if (currentView() === view) render();
    else location.hash = view;
}

function notice(message, error = false) {
    const area = byId("notice");
    area.textContent = message;
    area.classList.toggle("error", error);
    area.hidden = !message;
}

async function call(url, params) {
    const response = await fetch(url, params ? { method: "POST", body: new URLSearchParams(params) } : {});
    if (response.status === 401) {
        location.replace("/");
        throw new Error("Your session has ended.");
    }
    if (!response.ok) {
        const message = response.headers.get("Content-Type")?.includes("application/json")
            ? (await response.json()).error : (await response.text()).slice(0, 200);
        throw new Error(message || "The request failed.");
    }
    return response;
}

async function getApi(path) {
    return (await call(versionedApi + path)).json();
}

async function loadDirectory(after = null) {
    const request = ++directoryVersion;
    findingDirectory = true;
    const query = new URLSearchParams({ q: directoryQuery, limit: "25" });
    if (after) query.set("after", after);
    if (!after) directory = null;
    render();
    try {
        const page = await getApi("/players?" + query);
        if (request === directoryVersion) {
            directory = after && directory ? { ...page, players: [...directory.players, ...page.players] } : page;
        }
    } catch (error) {
        if (request === directoryVersion && currentView() === "profiles") notice(error.message, true);
    } finally {
        if (request === directoryVersion) {
            findingDirectory = false;
            render();
        }
    }
}

async function openProfile(id) {
    selectedProfile = id;
    profile = null;
    profileMatches = [];
    navigate("profiles");
    try {
        const current = await getApi("/players/" + encodeURIComponent(id));
        if (selectedProfile !== id) return;
        profile = current;
        render();
        if (currentView() === "profiles") byId("full-profile")?.focus();
        const recent = await getApi("/ranked/matches?" + new URLSearchParams({ player: id, limit: "10" }));
        if (selectedProfile === id) {
            profileMatches = recent;
            render();
        }
    } catch (error) {
        if (selectedProfile === id && currentView() === "profiles") {
            if (!profile) selectedProfile = null;
            notice(error.message, true);
            render();
        }
    }
}

async function loadRanked() {
    try {
        const [rules, standings, history] = await Promise.all([
            getApi("/ranked"), getApi("/leaderboards?metric=rating&limit=30"), getApi("/ranked/matches?limit=20"),
        ]);
        ranking = { rules, standings, matches: history };
    } catch (error) {
        if (currentView() === "ranked") notice(error.message, true);
    } finally {
        render();
    }
}

async function openMatch(id) {
    selectedMatch = id;
    matchDetails = null;
    navigate("ranked");
    try {
        const match = await getApi("/ranked/matches/" + encodeURIComponent(id));
        if (selectedMatch !== id) return;
        matchDetails = match;
        render();
        if (currentView() === "ranked") byId("match-detail")?.focus();
    } catch (error) {
        if (selectedMatch === id && currentView() === "ranked") {
            selectedMatch = null;
            notice(error.message, true);
            render();
        }
    }
}

async function refresh(manual = false) {
    if (loading) return;
    loading = true;
    if (manual) byId("refresh").disabled = true;
    try {
        data = await (await call("/api/state")).json();
        byId("instance-name").textContent = data.local.name;
        byId("instance-id").textContent = data.local.id;
        byId("source-label").textContent = "Fictional demo data";
        byId("source-label").hidden = !data.demo;
        if ((manual || !pluginData) && ["settings", "data"].includes(currentView())) await loadPluginData();
        if (currentView() === "profiles" && (manual || (!directory && !findingDirectory))) await loadDirectory();
        if (currentView() === "ranked" && (manual || !ranking)) await loadRanked();
        if (manual || !content.contains(document.activeElement)) render();
        if (manual) notice("Console refreshed.");
    } catch (error) {
        notice("Console data could not be loaded. " + error.message, true);
    } finally {
        loading = false;
        byId("refresh").disabled = false;
    }
}

async function loadPluginData() {
    if (pluginDataLoading) return;
    pluginDataLoading = true;
    try {
        pluginData = await (await call("/api/plugin-data")).json();
    } catch (error) {
        notice("Could not load plugin data. " + error.message, true);
    } finally {
        pluginDataLoading = false;
    }
}

async function changeData(operation, fields = {}) {
    if (dataOperation) return;
    dataOperation = true;
    render();
    try {
        const { message } = await (await call("/api/plugin-data/" + operation, fields)).json();
        notice(message);
        if (operation === "edit") {
            selectedData = "";
            editedFields = {};
        }
    } catch (error) {
        notice(error.message, true);
    } finally {
        await loadPluginData();
        dataOperation = false;
        render();
    }
}

async function requestPeer(id) {
    requests.add(id);
    notice("Request sent to " + id + "…");
    render();
    try {
        const response = await call("/api/peer-request", { server: id });
        const { ticket } = await response.json();
        const query = new URLSearchParams({ server: id, ticket });
        for (let attempt = 0; attempt < 14; attempt++) {
            const report = await call("/api/peer-response?" + query);
            if (report.status === 200) {
                const snapshot = await report.json();
                if (snapshot.id !== id || !Array.isArray(snapshot.players)) throw new Error("The peer sent an invalid snapshot.");
                peerReports.set(id, snapshot);
                notice("Snapshot received from " + id + ".");
                return;
            }
            await new Promise(resolve => setTimeout(resolve, 650));
        }
        throw new Error("The peer did not respond in time.");
    } catch (error) {
        notice(error.message, true);
    } finally {
        requests.delete(id);
        render();
    }
}

async function reload() {
    reloading = true;
    notice("Reloading interface files…");
    render();
    try {
        await call("/api/reload-interface", {});
        notice(data.demo ? "Demo reload completed. The preview uses sample data." : "Language and menu files reloaded.");
    } catch (error) {
        notice(error.message, true);
    } finally {
        reloading = false;
        render();
    }
}

async function announce(message) {
    announcing = true;
    render();
    try {
        const { recipients } = await (await call("/api/announce", { message })).json();
        notice(data.demo ? "Demo announcement completed for " + recipients + " sample players."
            : "Announcement delivered to " + recipients + " local players.");
        draft = "";
    } catch (error) {
        notice(error.message, true);
    } finally {
        announcing = false;
        render();
        if (currentView() === "operations") byId("announcement-input")?.focus();
    }
}

window.addEventListener("hashchange", () => {
    notice("");
    render();
    byId("workspace").focus();
    if (currentView() === "servers" && selection) byId("server-detail")?.focus();
    if (["settings", "data"].includes(currentView())) loadPluginData().then(render);
    if (currentView() === "profiles") loadDirectory();
    if (currentView() === "ranked") loadRanked();
});
document.querySelector(".skip-link").addEventListener("click", event => {
    event.preventDefault();
    byId("workspace").focus();
});
for (const link of nav) link.addEventListener("click", () => { filter.value = ""; });
byId("search").addEventListener("submit", event => {
    event.preventDefault();
    navigate("search");
});
filter.addEventListener("input", render);
byId("refresh").addEventListener("click", () => refresh(true));
document.addEventListener("keydown", event => {
    if ((event.ctrlKey || event.metaKey) && event.key.toLowerCase() === "k") {
        event.preventDefault();
        search.focus();
        search.select();
    }
});
render();
refresh();
applyPreferences();
themePreference?.addEventListener("change", applyPreferences);
