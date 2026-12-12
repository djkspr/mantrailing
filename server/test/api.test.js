'use strict';

// Tests de l'API contre une vraie base MariaDB (npm run db:local), neuve et construite par les migrations,
// connexion Google simulée.
const { test, before, after, beforeEach } = require('node:test');
const assert = require('node:assert/strict');
const { createApp } = require('../src/app');
const { freshDatabase } = require('./helpers/db');

let db;
let knex;
// Vérifications directes en base : knex.raw rend [lignes, champs], comme mysql2.
const pool = { query: (statement, params) => knex.raw(statement, params ?? []) };

// Jeton Google de test : « google:<sub>:<nom> » ; tout autre jeton est refusé.
async function verifyGoogleToken(idToken) {
  const [prefix, sub, name] = idToken.split(':');
  if (prefix !== 'google' || !sub) throw new Error('jeton invalide');
  return { sub, email: `${sub}@exemple.fr`, name };
}

let server;
let base;

// Faux GitHub : tickets reçus, et panne simulée à la demande.
const issues = [];
let githubDown = false;
const github = {
  async createIssue(issue) {
    if (githubDown) throw new Error('GitHub 500');
    issues.push(issue);
    return { number: issues.length, html_url: `https://github.com/exemple/mantrailing/issues/${issues.length}` };
  },
};

before(async () => {
  ({ db, knex } = await freshDatabase());
  const app = createApp({ db, verifyGoogleToken, version: { commit: 'test' }, rateLimits: false, github });
  await new Promise((resolve) => {
    server = app.listen(0, resolve);
  });
  base = `http://127.0.0.1:${server.address().port}`;
});

after(async () => {
  server.close();
  await db.destroy();
  await knex.destroy();
});

beforeEach(async () => {
  issues.length = 0;
  githubDown = false;
  for (const table of ['feedback_screenshots', 'live_notes', 'live_points', 'live_searches', 'items', 'invites', 'team_members', 'teams', 'sessions', 'users']) {
    await pool.query(`DELETE FROM ${table}`);
  }
});

async function call(method, path, { token, body } = {}) {
  const res = await fetch(base + path, {
    method,
    headers: {
      ...(body ? { 'content-type': 'application/json' } : {}),
      ...(token ? { authorization: `Bearer ${token}` } : {}),
    },
    body: body ? JSON.stringify(body) : undefined,
  });
  const text = await res.text();
  return { status: res.status, body: text ? JSON.parse(text) : null };
}

async function signIn(sub, name = sub) {
  const res = await call('POST', '/auth/google', { body: { idToken: `google:${sub}:${name}` } });
  assert.equal(res.status, 200);
  return res.body.token;
}

const item = (id, updatedAt, json = `{"v":${updatedAt}}`, kind = 'SESSION') => ({
  kind,
  id,
  updatedAt,
  deleted: false,
  json,
});

const push = (token, space, items) => call('POST', `/spaces/${space}/items`, { token, body: { items } });
const pull = (token, space, after = 0) => call('GET', `/spaces/${space}/items?after=${after}`, { token });

// ---------- Connexion ----------

test('connexion Google : compte créé, jeton propre à l’appli, profil', async () => {
  const token = await signIn('alice', 'Alice');
  const me = await call('GET', '/me', { token });
  assert.equal(me.status, 200);
  assert.equal(me.body.user.name, 'Alice');
  assert.deepEqual(me.body.teams, []);

  // Seconde connexion du même compte : même utilisateur, nouveau jeton.
  const again = await signIn('alice', 'Alice');
  assert.notEqual(again, token);
  assert.equal((await call('GET', '/me', { token: again })).body.user.id, me.body.user.id);
  // Le jeton n'est gardé que sous forme d'empreinte.
  const [[row]] = await pool.query('SELECT COUNT(*) AS n FROM sessions WHERE token_hash = ?', [token]);
  assert.equal(row.n, 0);
});

test('jeton Google refusé, jeton de l’appli absent ou inconnu', async () => {
  assert.equal((await call('POST', '/auth/google', { body: { idToken: 'faux-jeton-123' } })).status, 401);
  assert.equal((await call('GET', '/me')).status, 401);
  assert.equal((await call('GET', '/me', { token: 'inconnu' })).status, 401);
});

test('déconnexion : le jeton ne sert plus', async () => {
  const token = await signIn('alice');
  assert.equal((await call('POST', '/auth/logout', { token })).status, 204);
  assert.equal((await call('GET', '/me', { token })).status, 401);
});

// ---------- Espace perso ----------

test('espace perso : envoi puis réception, curseur, chacun le sien', async () => {
  const alice = await signIn('alice');
  const bob = await signIn('bob');
  assert.equal((await push(alice, 'perso', [item('s1', 100), item('d1', 100, '{}', 'DOG')])).status, 200);

  const first = await pull(alice, 'perso');
  assert.deepEqual(first.body.items.map((i) => i.id), ['s1', 'd1']);
  assert.equal((await pull(alice, 'perso', first.body.cursor)).body.items.length, 0);

  // L'espace perso de Bob est vide : il ne voit rien de celui d'Alice.
  assert.equal((await pull(bob, 'perso')).body.items.length, 0);
  assert.equal((await call('GET', '/spaces/perso/items/SESSION/s1', { token: bob })).status, 404);
  assert.equal((await call('GET', '/spaces/perso/items/SESSION/s1', { token: alice })).body.json, '{"v":100}');
});

test('la version la plus récente l’emporte, une plus ancienne est ignorée', async () => {
  const alice = await signIn('alice');
  await push(alice, 'perso', [item('s1', 300, 'récente')]);
  const { cursor } = (await pull(alice, 'perso')).body;
  await push(alice, 'perso', [item('s1', 200, 'ancienne')]);

  const stored = await call('GET', '/spaces/perso/items/SESSION/s1', { token: alice });
  assert.equal(stored.body.json, 'récente');
  assert.equal(stored.body.updatedAt, 300);
  // Version ignorée : rien de nouveau à recevoir.
  assert.equal((await pull(alice, 'perso', cursor)).body.items.length, 0);

  await push(alice, 'perso', [item('s1', 400, 'plus récente')]);
  assert.deepEqual((await pull(alice, 'perso', cursor)).body.items.map((i) => i.json), ['plus récente']);
});

test('suppression transmise, contenu effacé du serveur', async () => {
  const alice = await signIn('alice');
  await push(alice, 'perso', [item('s1', 100)]);
  const { cursor } = (await pull(alice, 'perso')).body;
  await push(alice, 'perso', [{ kind: 'SESSION', id: 's1', updatedAt: 200, deleted: true, json: '{"x":1}' }]);

  const changes = (await pull(alice, 'perso', cursor)).body.items;
  assert.deepEqual(changes, [{ kind: 'SESSION', id: 's1', updatedAt: 200, deleted: true, json: null }]);
  assert.equal((await call('GET', '/spaces/perso/items/SESSION/s1', { token: alice })).status, 404);
  const [[row]] = await pool.query("SELECT json FROM items WHERE item_id = 's1'");
  assert.equal(row.json, null);
});

test('réception par pages', async () => {
  const alice = await signIn('alice');
  await push(alice, 'perso', Array.from({ length: 250 }, (_, i) => item(`s${i}`, 1)));
  const page1 = (await pull(alice, 'perso')).body;
  assert.equal(page1.items.length, 200);
  assert.equal(page1.more, true);
  const page2 = (await pull(alice, 'perso', page1.cursor)).body;
  assert.equal(page2.items.length, 50);
  assert.equal(page2.more, false);
});

test('envois invalides refusés', async () => {
  const alice = await signIn('alice');
  assert.equal((await push(alice, 'perso', [{ ...item('s1', 1), kind: 'AUTRE' }])).status, 400);
  assert.equal((await push(alice, 'perso', [item('../x', 1)])).status, 400);
  assert.equal((await push(alice, 'perso', [item('s1', 1, 'x'.repeat(1_000_001))])).status, 400);
});

// ---------- Équipes ----------

test('équipe : invitation, adhésion, partage limité aux éléments de l’équipe', async () => {
  const alice = await signIn('alice', 'Alice');
  const bob = await signIn('bob', 'Bob');
  const team = (await call('POST', '/teams', { token: alice, body: { name: '  Club canin  ' } })).body;
  assert.equal(team.name, 'Club canin');

  // Avant d'y être invité, Bob ne voit pas l'équipe (404, comme si elle n'existait pas).
  await push(alice, team.id, [item('club-1', 100)]);
  await push(alice, 'perso', [item('perso-alice', 100)]);
  assert.equal((await pull(bob, team.id)).status, 404);
  assert.equal((await call('POST', `/teams/${team.id}/invites`, { token: bob })).status, 404);

  const invite = (await call('POST', `/teams/${team.id}/invites`, { token: alice })).body;
  assert.match(invite.code, /^[A-HJKMNP-Z2-9]{8}$/);
  const typed = `${invite.code.slice(0, 4).toLowerCase()}-${invite.code.slice(4)}`;
  const joined = await call('POST', '/teams/join', { token: bob, body: { code: typed } });
  assert.equal(joined.status, 200);
  assert.deepEqual(Object.values(joined.body.members).sort(), ['Alice', 'Bob']);

  // Bob voit ce qui a été fait dans l'équipe, et seulement ça.
  assert.deepEqual((await pull(bob, team.id)).body.items.map((i) => i.id), ['club-1']);
  assert.deepEqual((await pull(bob, 'perso')).body.items, []);
  // Ce que Bob ajoute dans l'équipe, Alice le reçoit ; son perso reste à lui.
  await push(bob, team.id, [item('club-2', 100)]);
  await push(bob, 'perso', [item('perso-bob', 100)]);
  assert.deepEqual((await pull(alice, team.id)).body.items.map((i) => i.id), ['club-1', 'club-2']);
  assert.deepEqual((await pull(alice, 'perso')).body.items.map((i) => i.id), ['perso-alice']);

  const me = (await call('GET', '/me', { token: bob })).body;
  assert.deepEqual(me.teams.map((t) => t.name), ['Club canin']);
});

test('code d’invitation inconnu ou expiré', async () => {
  const alice = await signIn('alice');
  const bob = await signIn('bob');
  const team = (await call('POST', '/teams', { token: alice, body: { name: 'Famille' } })).body;
  const { code } = (await call('POST', `/teams/${team.id}/invites`, { token: alice })).body;
  await pool.query('UPDATE invites SET expires_at = NOW() - INTERVAL 1 DAY WHERE code = ?', [code]);

  assert.equal((await call('POST', '/teams/join', { token: bob, body: { code } })).status, 410);
  assert.equal((await call('POST', '/teams/join', { token: bob, body: { code: 'ZZZZZZZZ' } })).status, 404);
  assert.equal((await pull(bob, team.id)).status, 404);
});

test('quitter une équipe ; le dernier membre emporte l’équipe et ses données', async () => {
  const alice = await signIn('alice');
  const bob = await signIn('bob');
  const team = (await call('POST', '/teams', { token: alice, body: { name: 'Famille' } })).body;
  const { code } = (await call('POST', `/teams/${team.id}/invites`, { token: alice })).body;
  await call('POST', '/teams/join', { token: bob, body: { code } });
  await push(alice, team.id, [item('f1', 1)]);

  assert.equal((await call('DELETE', `/teams/${team.id}/members/me`, { token: bob })).status, 204);
  assert.equal((await pull(bob, team.id)).status, 404);
  assert.equal((await pull(alice, team.id)).body.items.length, 1);

  await call('DELETE', `/teams/${team.id}/members/me`, { token: alice });
  const [[{ n }]] = await pool.query("SELECT COUNT(*) AS n FROM items WHERE space = ?", [`t:${team.id}`]);
  assert.equal(n, 0);
  const [[{ t }]] = await pool.query('SELECT COUNT(*) AS t FROM teams');
  assert.equal(t, 0);
});

test('suppression du compte : perso effacé, équipes partagées conservées pour les autres', async () => {
  const alice = await signIn('alice');
  const bob = await signIn('bob');
  const shared = (await call('POST', '/teams', { token: alice, body: { name: 'Club' } })).body;
  const alone = (await call('POST', '/teams', { token: alice, body: { name: 'Solo' } })).body;
  const { code } = (await call('POST', `/teams/${shared.id}/invites`, { token: alice })).body;
  await call('POST', '/teams/join', { token: bob, body: { code } });
  await push(alice, 'perso', [item('p1', 1)]);
  await push(alice, shared.id, [item('c1', 1)]);
  await push(alice, alone.id, [item('a1', 1)]);

  assert.equal((await call('DELETE', '/me', { token: alice })).status, 204);
  assert.equal((await call('GET', '/me', { token: alice })).status, 401);

  const [rows] = await pool.query('SELECT item_id FROM items ORDER BY item_id');
  assert.deepEqual(rows.map((r) => r.item_id), ['c1']);
  const bobTeams = (await call('GET', '/me', { token: bob })).body.teams;
  assert.deepEqual(bobTeams.map((t) => [t.name, Object.keys(t.members).length]), [['Club', 1]]);
});

// ---------- Recherche en direct (mode coach) ----------

/** Alice (maître-chien) et Bob (coach) dans la même équipe ; Carole n'en est pas. */
async function liveTeam() {
  const alice = await signIn('alice', 'Alice');
  const bob = await signIn('bob', 'Bob');
  const carole = await signIn('carole', 'Carole');
  const team = (await call('POST', '/teams', { token: alice, body: { name: 'Club' } })).body;
  const { code } = (await call('POST', `/teams/${team.id}/invites`, { token: alice })).body;
  await call('POST', '/teams/join', { token: bob, body: { code } });
  return { alice, bob, carole, team };
}

test('direct : le coach suit la trace du chien, ses notes arrivent au maître-chien', async () => {
  const { alice, bob, team } = await liveTeam();
  const live = `/spaces/${team.id}/live`;
  assert.equal((await call('PUT', `${live}/s1`, { token: alice, body: { dogName: 'Rex', startedAt: 1000, trailId: 'p1' } })).status, 204);

  const list = (await call('GET', live, { token: bob })).body.searches;
  assert.deepEqual(
    list.map((s) => [s.id, s.dogName, s.handlerName, s.startedAt, s.trailId, s.mine]),
    [['s1', 'Rex', 'Alice', 1000, 'p1', false]],
  );
  assert.equal((await call('GET', live, { token: alice })).body.searches[0].mine, true);

  const points = [1001, 1002, 1003].map((t) => ({ t, lat: 48 + t / 1e6, lon: 2 }));
  assert.equal((await call('POST', `${live}/s1/points`, { token: alice, body: { points } })).body.received, 3);
  // Envoi répété après une coupure réseau : rien en double.
  await call('POST', `${live}/s1/points`, { token: alice, body: { points: points.slice(2) } });
  let seen = (await call('GET', `${live}/s1?after=1001`, { token: bob })).body;
  assert.deepEqual(seen.points.map((p) => p.t), [1002, 1003]);

  const note = { id: 'n1', json: '{"type":"HESITATION","time":1002}' };
  assert.equal((await call('POST', `${live}/s1/notes`, { token: bob, body: note })).status, 201);
  await call('POST', `${live}/s1/notes`, { token: bob, body: note });
  seen = (await call('GET', `${live}/s1`, { token: alice })).body;
  assert.equal(seen.notes.length, 1);
  assert.deepEqual([seen.notes[0].id, seen.notes[0].author, seen.notes[0].json], ['n1', 'Bob', note.json]);
  const after = (await call('GET', `${live}/s1?notesAfter=${seen.notes[0].seq}`, { token: alice })).body;
  assert.deepEqual(after.notes, []);

  // Terminée : plus proposée, mais encore lisible (le coach rattrape les dernières positions).
  await call('PUT', `${live}/s1`, { token: alice, body: { dogName: 'Rex', startedAt: 1000, ended: true } });
  assert.deepEqual((await call('GET', live, { token: bob })).body.searches, []);
  assert.equal((await call('GET', `${live}/s1`, { token: bob })).body.search.ended, true);
});

test('direct : hors de l’équipe rien n’est visible, seul le maître-chien publie sa trace', async () => {
  const { alice, bob, carole, team } = await liveTeam();
  const live = `/spaces/${team.id}/live`;
  await call('PUT', `${live}/s1`, { token: alice, body: { dogName: 'Rex', startedAt: 1000 } });

  assert.equal((await call('GET', live, { token: carole })).status, 404);
  assert.equal((await call('GET', `${live}/s1`, { token: carole })).status, 404);
  assert.equal((await call('POST', `${live}/s1/notes`, { token: carole, body: { id: 'n1', json: '{}' } })).status, 404);
  // Bob ne peut ni réécrire la recherche d'Alice ni y ajouter des positions.
  assert.equal((await call('PUT', `${live}/s1`, { token: bob, body: { dogName: 'Faux', startedAt: 1 } })).status, 404);
  const p = { points: [{ t: 1, lat: 48, lon: 2 }] };
  assert.equal((await call('POST', `${live}/s1/points`, { token: bob, body: p })).status, 404);
  assert.equal((await call('GET', `${live}/inconnue`, { token: bob })).status, 404);
  assert.equal((await call('PUT', `${live}/s2`, { token: alice, body: { dogName: '', startedAt: 1 } })).status, 400);
});

test('direct : recherches abandonnées masquées, effacées après 2 jours, et avec l’équipe', async () => {
  const { alice, bob, team } = await liveTeam();
  const live = `/spaces/${team.id}/live`;
  await call('PUT', `${live}/old`, { token: alice, body: { dogName: 'Rex', startedAt: 1 } });
  await call('POST', `${live}/old/points`, { token: alice, body: { points: [{ t: 1, lat: 48, lon: 2 }] } });
  await pool.query("UPDATE live_searches SET updated_at = NOW() - INTERVAL 1 HOUR WHERE search_id = 'old'");
  assert.deepEqual((await call('GET', live, { token: bob })).body.searches, []);

  await pool.query("UPDATE live_searches SET updated_at = NOW() - INTERVAL 3 DAY WHERE search_id = 'old'");
  await call('PUT', `${live}/new`, { token: alice, body: { dogName: 'Nala', startedAt: 2 } });
  const [[{ n }]] = await pool.query("SELECT COUNT(*) AS n FROM live_points WHERE search_id = 'old'");
  assert.equal(n, 0);
  assert.equal((await call('GET', `${live}/old`, { token: bob })).status, 404);

  await call('DELETE', `/teams/${team.id}/members/me`, { token: bob });
  await call('DELETE', `/teams/${team.id}/members/me`, { token: alice });
  const [[{ s }]] = await pool.query('SELECT COUNT(*) AS s FROM live_searches');
  assert.equal(s, 0);
});

test('éléments « COACH » (notes du coach) synchronisés comme les autres', async () => {
  const { alice, bob, team } = await liveTeam();
  await push(bob, team.id, [item('c1', 5, '{"notes":[]}', 'COACH')]);
  assert.deepEqual((await pull(alice, team.id)).body.items.map((i) => [i.kind, i.id]), [['COACH', 'c1']]);
});

test('version et routes inconnues', async () => {
  assert.equal((await call('GET', '/version')).body.commit, 'test');
  assert.equal((await call('GET', '/nimporte-quoi')).status, 404);
});

// ---------- Signaler un problème ----------

const report = (extra = {}) => ({
  category: 'bug',
  title: 'La carte reste grise',
  description: 'Après une recherche, la carte ne s’affiche plus.\nIl faut relancer l’appli.',
  app: { version: '1.0.69 (69)', android: '15 (API 35)', device: 'Google Pixel 8' },
  ...extra,
});
// Plus petit JPEG reconnu : signature FF D8 FF suivie de quelques octets.
const jpeg = Buffer.from([0xff, 0xd8, 0xff, 0xe0, 0, 0x10, 0x4a, 0x46, 0x49, 0x46, 0, 1, 0xff, 0xd9]);

test('signalement sans compte : ticket GitHub avec la version de l’appli, rien qui identifie la personne', async () => {
  const res = await call('POST', '/feedback', { body: report({ category: 'suggestion', title: '  Mode nuit  ' }) });
  assert.equal(res.status, 201);
  assert.deepEqual(res.body, { number: 1, url: 'https://github.com/exemple/mantrailing/issues/1' });
  assert.equal(issues.length, 1);
  const [issue] = issues;
  assert.equal(issue.title, '[Suggestion] Mode nuit');
  assert.deepEqual(issue.labels, ['signalement-appli', 'enhancement']);
  assert.match(issue.body, /^\*\*Appli :\*\* 1\.0\.69 \(69\)\n\*\*Android :\*\* 15 \(API 35\)\n\*\*Téléphone :\*\* Google Pixel 8\n/);
  assert.match(issue.body, /\n\nAprès une recherche, la carte ne s’affiche plus\.\nIl faut relancer l’appli\.$/);
  assert.doesNotMatch(issue.body, /Signalé par|@/, 'rien qui identifie la personne');
  assert.doesNotMatch(issue.body, /capture/);
});

test('signalement avec capture : image gardée et servie à une adresse impossible à deviner', async () => {
  const res = await call('POST', '/feedback', { body: report({ screenshot: jpeg.toString('base64') }) });
  assert.equal(res.status, 201);
  assert.deepEqual(issues[0].labels, ['signalement-appli', 'bug']);
  const url = /!\[capture d'écran\]\((http[^)]+)\)/.exec(issues[0].body)?.[1];
  assert.ok(url, issues[0].body);
  const id = url.split('/').pop();
  assert.match(id, /^[0-9a-f]{32}$/);
  const image = await fetch(`${base}/feedback/screenshots/${id}`);
  assert.equal(image.status, 200);
  assert.equal(image.headers.get('content-type'), 'image/jpeg');
  assert.deepEqual(Buffer.from(await image.arrayBuffer()), jpeg);
  assert.equal((await fetch(`${base}/feedback/screenshots/${'0'.repeat(32)}`)).status, 404);
  assert.equal((await fetch(`${base}/feedback/screenshots/../me`)).status, 404);
});

test('signalement refusé : champs manquants, capture qui n’est pas une image, GitHub en panne', async () => {
  assert.equal((await call('POST', '/feedback', { body: report({ title: 'ab' }) })).status, 400);
  assert.equal((await call('POST', '/feedback', { body: report({ category: 'autre' }) })).status, 400);
  assert.equal((await call('POST', '/feedback', { body: { ...report(), app: undefined } })).status, 400);
  const notImage = await call('POST', '/feedback', { body: report({ screenshot: Buffer.from('<script>alert(1)</script>').toString('base64') }) });
  assert.equal(notImage.status, 400);
  assert.match(notImage.body.error, /Capture/);
  assert.equal(issues.length, 0);

  githubDown = true;
  const down = await call('POST', '/feedback', { body: report({ screenshot: jpeg.toString('base64') }) });
  assert.equal(down.status, 502);
  assert.match(down.body.error, /réessaie/);
  const [rows] = await pool.query('SELECT COUNT(*) AS n FROM feedback_screenshots');
  assert.equal(Number(rows[0].n), 0, 'capture d’un signalement non envoyé effacée');
});

test('signalement sans GitHub configuré : indisponible', async () => {
  const app = createApp({ db, verifyGoogleToken, rateLimits: false });
  const other = await new Promise((resolve) => {
    const s = app.listen(0, () => resolve(s));
  });
  try {
    const res = await fetch(`http://127.0.0.1:${other.address().port}/feedback`, {
      method: 'POST',
      headers: { 'content-type': 'application/json' },
      body: JSON.stringify(report()),
    });
    assert.equal(res.status, 503);
  } finally {
    other.close();
  }
});

test('signalements limités : 5 par heure et par adresse, les envois refusés par l’API ne comptent pas', async () => {
  const app = createApp({ db, verifyGoogleToken, rateLimits: true, github });
  const other = await new Promise((resolve) => {
    const s = app.listen(0, () => resolve(s));
  });
  const send = (body) =>
    fetch(`http://127.0.0.1:${other.address().port}/feedback`, {
      method: 'POST',
      headers: { 'content-type': 'application/json' },
      body: JSON.stringify(body),
    });
  try {
    assert.equal((await send(report({ title: 'ab' }))).status, 400, 'formulaire incomplet : rendu');
    for (let i = 1; i <= 5; i++) assert.equal((await send(report())).status, 201, `envoi ${i}`);
    const refused = await send(report());
    assert.equal(refused.status, 429);
    assert.equal(refused.headers.get('retry-after'), '3600');
    assert.match((await refused.json()).error, /Trop de signalements/);
    assert.equal(issues.length, 5, 'pas de ticket au-delà de la limite');
  } finally {
    other.close();
  }
});
