'use strict';

const crypto = require('node:crypto');
const express = require('express');
const rateLimit = require('express-rate-limit');
const { sql } = require('kysely');
const { z } = require('zod');
const { createDeployRouter } = require('./deploy');

/** Limites : un élément (une recherche avec sa trace) dépasse rarement quelques centaines de Ko. */
const MAX_ITEM_JSON = 1_000_000;
const MAX_PULL_BYTES = 5_000_000;
const PULL_PAGE = 200;
const INVITE_DAYS = 7;
const INVITE_ALPHABET = 'ABCDEFGHJKMNPQRSTUVWXYZ23456789';
const MAX_TEAMS_PER_USER = 50;
/** Recherche en direct : listée si non terminée et mise à jour depuis moins de 30 min ; effacée après 2 jours. */
const LIVE_ACTIVE_MINUTES = 30;
const LIVE_KEEP_HOURS = 48;
const MAX_LIVE_POINTS_PER_CALL = 600;
const MAX_LIVE_POINTS_READ = 20_000;

const sha256 = (value) => crypto.createHash('sha256').update(value).digest('hex');
const randomId = (length, alphabet) =>
  Array.from(crypto.randomBytes(length), (b) => alphabet[b % alphabet.length]).join('');

class HttpError extends Error {
  constructor(status, message) {
    super(message);
    this.status = status;
  }
}

const itemSchema = z.object({
  kind: z.enum(['SESSION', 'TRAIL', 'DOG', 'COACH']),
  id: z.string().regex(/^[A-Za-z0-9_-]{1,64}$/),
  updatedAt: z.number().int().nonnegative(),
  deleted: z.boolean(),
  json: z.string().max(MAX_ITEM_JSON).nullable(),
});

const liveIdSchema = z.string().regex(/^[A-Za-z0-9_-]{1,64}$/);
const liveSearchSchema = z.object({
  dogName: z.string().trim().min(1).max(60),
  startedAt: z.number().int().nonnegative(),
  trailId: liveIdSchema.nullable().optional(),
  ended: z.boolean().optional(),
});
const livePointsSchema = z.object({
  points: z
    .array(z.object({ t: z.number().int().nonnegative(), lat: z.number().min(-90).max(90), lon: z.number().min(-180).max(180) }))
    .max(MAX_LIVE_POINTS_PER_CALL),
});
const liveNoteSchema = z.object({ id: liveIdSchema, json: z.string().min(2).max(4000) });

/** Capture d'écran : 2 Mo au plus une fois décodée (l'appli l'envoie réduite, en JPEG). */
const MAX_SCREENSHOT_BYTES = 2_000_000;
const feedbackSchema = z.object({
  category: z.enum(['bug', 'suggestion']),
  title: z.string().trim().min(3).max(120),
  description: z.string().trim().min(1).max(5000),
  app: z.object({
    version: z.string().max(40),
    android: z.string().max(40),
    device: z.string().max(80),
  }),
  screenshot: z.string().max(Math.ceil((MAX_SCREENSHOT_BYTES * 4) / 3) + 4).nullable().optional(),
});

/** Image en base64 → octets et type, si c'est bien un JPEG ou un PNG (null sinon). */
function decodeImage(base64) {
  const data = Buffer.from(base64, 'base64');
  if (data.length < 8 || data.length > MAX_SCREENSHOT_BYTES) return null;
  if (data[0] === 0xff && data[1] === 0xd8 && data[2] === 0xff) return { mime: 'image/jpeg', data };
  if (data.subarray(0, 8).equals(Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a]))) return { mime: 'image/png', data };
  return null;
}

/** Corps du ticket : texte de la personne, puis la version de l'appli et le téléphone. */
function feedbackBody(report, screenshotUrl) {
  const oneLine = (value) => value.replace(/[\r\n|]+/g, ' ').trim();
  const lines = [
    report.description,
    '',
    '---',
    `**Appli :** ${oneLine(report.app.version)} · **Android :** ${oneLine(report.app.android)} · **Téléphone :** ${oneLine(report.app.device)}`,
    '_Envoyé depuis l’appli (Paramètres › Signaler un problème)._',
  ];
  if (screenshotUrl) lines.push('', `![capture d’écran](${screenshotUrl})`);
  return lines.join('\n');
}

/**
 * API de la sauvegarde en ligne de Mantrailing.
 * - Connexion : le téléphone envoie le jeton Google de l'utilisateur, l'API rend son propre jeton.
 * - Espaces : « perso » (soi seul) ou une équipe dont on est membre. Une équipe ne voit que ses
 *   éléments ; un espace auquel on n'a pas accès répond 404, sans dire s'il existe.
 *
 * @param {object} deps
 * @param {import('kysely').Kysely<import('./db/types').DB>} deps.db requêtes (Kysely, comme l'API de la brasserie)
 * @param {(idToken: string) => Promise<{sub: string, email?: string, name?: string}>} deps.verifyGoogleToken
 * @param {object} [deps.version] commit déployé, renvoyé par GET /version
 * @param {{createIssue: (issue: {title: string, body: string, labels: string[]}) => Promise<{number: number, html_url: string}>}|null} [deps.github]
 *   tickets des signalements (src/github.js) ; null : « Signaler un problème » indisponible
 */
function createApp({ db, verifyGoogleToken, version = {}, rateLimits = true, deploy = null, github = null }) {
  const app = express();
  app.disable('x-powered-by');
  app.set('trust proxy', 1); // Passenger / proxy o2switch : vraie adresse du client pour les limites.
  app.use(express.json({ limit: '12mb' }));
  if (rateLimits) {
    app.use(rateLimit({ windowMs: 60_000, limit: 300, standardHeaders: 'draft-8', legacyHeaders: false }));
  }
  const authLimiter = rateLimits
    ? rateLimit({ windowMs: 60_000, limit: 20, standardHeaders: 'draft-8', legacyHeaders: false })
    : (_req, _res, next) => next();
  // Signalements : quelques-uns par heure et par adresse suffisent, chacun ouvre un ticket public.
  const feedbackLimiter = rateLimits
    ? rateLimit({ windowMs: 3_600_000, limit: 5, standardHeaders: 'draft-8', legacyHeaders: false })
    : (_req, _res, next) => next();

  const wrap = (handler) => (req, res, next) => Promise.resolve(handler(req, res)).catch(next);
  const startedAt = new Date().toISOString();

  app.get('/', (_req, res) => res.json({ name: 'mantrailing-api' }));
  app.get('/version', (_req, res) => res.json({ ...version, startedAt }));

  // Installation des dépendances pendant un déploiement (secret DEPLOY_SECRET, cf. deploy.js).
  if (deploy) app.use('/deploy', createDeployRouter(deploy));

  // ---------- Connexion ----------

  app.post(
    '/auth/google',
    authLimiter,
    wrap(async (req, res) => {
      const { idToken } = z.object({ idToken: z.string().min(10) }).parse(req.body);
      let profile;
      try {
        profile = await verifyGoogleToken(idToken);
      } catch {
        throw new HttpError(401, 'Compte Google refusé.');
      }
      const name = (profile.name || profile.email?.split('@')[0] || 'Moi').slice(0, 100);
      await db
        .insertInto('users')
        .values({ google_sub: profile.sub, email: profile.email ?? null, name })
        .onDuplicateKeyUpdate({ email: sql`VALUES(email)`, name: sql`VALUES(name)` })
        .execute();
      const user = await db
        .selectFrom('users')
        .select(['id', 'email', 'name'])
        .where('google_sub', '=', profile.sub)
        .executeTakeFirstOrThrow();
      const token = crypto.randomBytes(32).toString('base64url');
      await db.insertInto('sessions').values({ token_hash: sha256(token), user_id: user.id }).execute();
      res.json({ token, user: publicUser(user) });
    })
  );

  async function authenticate(req) {
    const token = /^Bearer (.+)$/.exec(req.get('authorization') || '')?.[1];
    if (!token) throw new HttpError(401, 'Connexion requise.');
    const row = await db
      .selectFrom('sessions as s')
      .innerJoin('users as u', 'u.id', 's.user_id')
      .select(['u.id', 'u.email', 'u.name', 's.last_used_at'])
      .where('s.token_hash', '=', sha256(token))
      .executeTakeFirst();
    if (!row) throw new HttpError(401, 'Connexion expirée, reconnecte-toi.');
    req.user = row;
    req.tokenHash = sha256(token);
    // Date d'utilisation mise à jour au plus une fois par jour (une écriture de moins par requête).
    if (Date.now() - new Date(row.last_used_at).getTime() > 86_400_000) {
      await db.updateTable('sessions').set({ last_used_at: sql`NOW()` }).where('token_hash', '=', req.tokenHash).execute();
    }
  }
  const requireUser = (req, _res, next) => authenticate(req).then(() => next(), next);
  const authed = (handler) => [requireUser, wrap(handler)];

  app.post(
    '/auth/logout',
    ...authed(async (req, res) => {
      await db.deleteFrom('sessions').where('token_hash', '=', req.tokenHash).execute();
      res.status(204).end();
    })
  );

  // ---------- Compte et équipes ----------

  app.get(
    '/me',
    ...authed(async (req, res) => {
      res.json({ user: publicUser(req.user), teams: await teamsOf(req.user.id) });
    })
  );

  /** Supprime le compte : espace perso effacé, équipes quittées (celles des autres gardent leurs données). */
  app.delete(
    '/me',
    ...authed(async (req, res) => {
      for (const team of await teamsOf(req.user.id)) await leaveTeam(req.user.id, team.id);
      await db.deleteFrom('items').where('space', '=', `u:${req.user.id}`).execute();
      // Ses recherches en direct (positions de son chien), là où elles sont encore.
      const live = await db.selectFrom('live_searches').select(['space', 'search_id']).where('user_id', '=', req.user.id).execute();
      for (const row of live) await deleteLive(row.space, row.search_id);
      await db.deleteFrom('users').where('id', '=', req.user.id).execute();
      res.status(204).end();
    })
  );

  app.post(
    '/teams',
    ...authed(async (req, res) => {
      const { name } = z.object({ name: z.string().trim().min(1).max(60) }).parse(req.body);
      const { count } = await db
        .selectFrom('team_members')
        .select((eb) => eb.fn.countAll().as('count'))
        .where('user_id', '=', req.user.id)
        .executeTakeFirstOrThrow();
      if (Number(count) >= MAX_TEAMS_PER_USER) throw new HttpError(409, 'Trop d’équipes.');
      const id = randomId(16, 'abcdefghijklmnopqrstuvwxyz0123456789');
      await db.insertInto('teams').values({ id, name, owner_id: req.user.id }).execute();
      await db.insertInto('team_members').values({ team_id: id, user_id: req.user.id }).execute();
      res.status(201).json(await loadTeam(id));
    })
  );

  app.post(
    '/teams/:teamId/invites',
    ...authed(async (req, res) => {
      await requireMember(req.user.id, req.params.teamId);
      const code = randomId(8, INVITE_ALPHABET);
      const expiresAt = new Date(Date.now() + INVITE_DAYS * 86_400_000);
      await db
        .insertInto('invites')
        .values({ code, team_id: req.params.teamId, created_by: req.user.id, expires_at: expiresAt })
        .execute();
      res.status(201).json({ code, expiresAt: expiresAt.toISOString() });
    })
  );

  /** Rejoindre une équipe : on reçoit ce qui s'y fait ; rien de ce que l'on a n'y est envoyé. */
  app.post(
    '/teams/join',
    authLimiter,
    ...authed(async (req, res) => {
      const { code } = z.object({ code: z.string() }).parse(req.body);
      const normalized = code.toUpperCase().replace(/[^A-Z0-9]/g, '');
      const invite = await db
        .selectFrom('invites')
        .select(['team_id', 'expires_at'])
        .where('code', '=', normalized)
        .executeTakeFirst();
      if (!invite) throw new HttpError(404, 'Code d’invitation inconnu.');
      if (new Date(invite.expires_at).getTime() < Date.now()) throw new HttpError(410, 'Ce code d’invitation a expiré.');
      await db.insertInto('team_members').ignore().values({ team_id: invite.team_id, user_id: req.user.id }).execute();
      res.json(await loadTeam(invite.team_id));
    })
  );

  app.delete(
    '/teams/:teamId/members/me',
    ...authed(async (req, res) => {
      await requireMember(req.user.id, req.params.teamId);
      await leaveTeam(req.user.id, req.params.teamId);
      res.status(204).end();
    })
  );

  // ---------- Éléments d'un espace ----------

  /** « perso » ou une équipe dont l'utilisateur est membre ; sinon 404. */
  async function spaceOf(req) {
    const space = req.params.space;
    if (space === 'perso') return `u:${req.user.id}`;
    await requireMember(req.user.id, space);
    return `t:${space}`;
  }

  /** Envoi : la version la plus récente de chaque élément l'emporte (une plus ancienne est ignorée). */
  app.post(
    '/spaces/:space/items',
    ...authed(async (req, res) => {
      const space = await spaceOf(req);
      const { items } = z.object({ items: z.array(itemSchema).max(1000) }).parse(req.body);
      // Une seule connexion pour la transaction : LAST_INSERT_ID() rend le numéro réservé par cette connexion.
      await db.transaction().execute(async (trx) => {
        for (const item of items) {
          await sql`UPDATE counters SET value = LAST_INSERT_ID(value + 1) WHERE name = 'items'`.execute(trx);
          const { rows } = await sql`SELECT LAST_INSERT_ID() AS seq`.execute(trx);
          const seq = Number(rows[0].seq);
          const newer = sql`VALUES(updated_at) >= updated_at`;
          await trx
            .insertInto('items')
            .values({
              space,
              kind: item.kind,
              item_id: item.id,
              updated_at: item.updatedAt,
              deleted: item.deleted,
              json: item.deleted ? null : item.json,
              seq,
            })
            // updated_at en dernier : les affectations précédentes comparent encore l'ancienne valeur.
            .onDuplicateKeyUpdate({
              json: sql`IF(${newer}, VALUES(json), json)`,
              deleted: sql`IF(${newer}, VALUES(deleted), deleted)`,
              seq: sql`IF(${newer}, VALUES(seq), seq)`,
              updated_at: sql`GREATEST(updated_at, VALUES(updated_at))`,
            })
            .execute();
        }
      });
      res.json({ received: items.length });
    })
  );

  /** Réception : éléments écrits après le curseur [after], par pages (nombre et taille limités). */
  app.get(
    '/spaces/:space/items',
    ...authed(async (req, res) => {
      const space = await spaceOf(req);
      const after = z.coerce.number().int().nonnegative().catch(0).parse(req.query.after ?? 0);
      const rows = await db
        .selectFrom('items')
        .select(['kind', 'item_id', 'updated_at', 'deleted', 'json', 'seq'])
        .where('space', '=', space)
        .where('seq', '>', after)
        .orderBy('seq')
        .limit(PULL_PAGE)
        .execute();
      const items = [];
      let bytes = 0;
      for (const row of rows) {
        bytes += row.json?.length ?? 0;
        if (items.length > 0 && bytes > MAX_PULL_BYTES) break;
        items.push(row);
      }
      res.json({
        items: items.map(toItem),
        cursor: items.length ? Number(items[items.length - 1].seq) : after,
        more: items.length < rows.length || rows.length === PULL_PAGE,
      });
    })
  );

  /** Un élément complet, pour afficher ce qui n'est plus sur le téléphone. */
  app.get(
    '/spaces/:space/items/:kind/:id',
    ...authed(async (req, res) => {
      const space = await spaceOf(req);
      const row = await db
        .selectFrom('items')
        .select(['kind', 'item_id', 'updated_at', 'deleted', 'json', 'seq'])
        .where('space', '=', space)
        .where('kind', '=', req.params.kind)
        .where('item_id', '=', req.params.id)
        .executeTakeFirst();
      if (!row || row.deleted) throw new HttpError(404, 'Introuvable.');
      res.json(toItem(row));
    })
  );

  // ---------- Recherche en direct (mode coach) ----------
  // Le téléphone du maître-chien publie la recherche en cours et la trace du chien ; les autres membres de l'équipe
  // la suivent et y ajoutent leurs notes, qu'il reçoit pendant la recherche. Rien n'y reste plus de 2 jours.

  /** La recherche en direct [searchId] de l'espace, ou 404. */
  async function liveSearch(space, searchId) {
    const row = await db
      .selectFrom('live_searches')
      .selectAll()
      .where('space', '=', space)
      .where('search_id', '=', liveIdSchema.parse(searchId))
      .executeTakeFirst();
    if (!row) throw new HttpError(404, 'Introuvable.');
    return row;
  }

  /** Le maître-chien publie (met à jour, termine) sa recherche ; seul celui qui l'a lancée peut la modifier. */
  app.put(
    '/spaces/:space/live/:searchId',
    ...authed(async (req, res) => {
      const space = await spaceOf(req);
      const searchId = liveIdSchema.parse(req.params.searchId);
      const body = liveSearchSchema.parse(req.body);
      await purgeOldLive();
      const existing = await db
        .selectFrom('live_searches')
        .select('user_id')
        .where('space', '=', space)
        .where('search_id', '=', searchId)
        .executeTakeFirst();
      if (existing && Number(existing.user_id) !== Number(req.user.id)) throw new HttpError(404, 'Introuvable.');
      const values = {
        dog_name: body.dogName,
        handler_name: req.user.name,
        started_at: body.startedAt,
        trail_id: body.trailId ?? null,
        ended: body.ended ?? false,
        updated_at: new Date(),
      };
      if (existing) {
        await db.updateTable('live_searches').set(values).where('space', '=', space).where('search_id', '=', searchId).execute();
      } else {
        await db.insertInto('live_searches').values({ space, search_id: searchId, user_id: req.user.id, ...values }).execute();
      }
      res.status(204).end();
    })
  );

  /** Positions du chien, envoyées au fil de la recherche (une position déjà reçue est ignorée). */
  app.post(
    '/spaces/:space/live/:searchId/points',
    ...authed(async (req, res) => {
      const space = await spaceOf(req);
      const search = await liveSearch(space, req.params.searchId);
      if (Number(search.user_id) !== Number(req.user.id)) throw new HttpError(404, 'Introuvable.');
      const { points } = livePointsSchema.parse(req.body);
      if (points.length) {
        await db
          .insertInto('live_points')
          .ignore()
          .values(points.map((p) => ({ space, search_id: search.search_id, t: p.t, lat: p.lat, lon: p.lon })))
          .execute();
      }
      await db
        .updateTable('live_searches')
        .set({ updated_at: new Date() })
        .where('space', '=', space)
        .where('search_id', '=', search.search_id)
        .execute();
      res.json({ received: points.length });
    })
  );

  /** Recherches en cours dans l'espace, à suivre. */
  app.get(
    '/spaces/:space/live',
    ...authed(async (req, res) => {
      const space = await spaceOf(req);
      const rows = await db
        .selectFrom('live_searches')
        .selectAll()
        .where('space', '=', space)
        .where('ended', '=', false)
        .where('updated_at', '>', new Date(Date.now() - LIVE_ACTIVE_MINUTES * 60_000))
        .orderBy('started_at', 'desc')
        .execute();
      res.json({ searches: rows.map((row) => toLiveSearch(row, req.user.id)) });
    })
  );

  /** Une recherche en direct : positions après [after] (secondes), notes après [notesAfter] (numéro d'arrivée). */
  app.get(
    '/spaces/:space/live/:searchId',
    ...authed(async (req, res) => {
      const space = await spaceOf(req);
      const search = await liveSearch(space, req.params.searchId);
      const after = z.coerce.number().int().nonnegative().catch(0).parse(req.query.after ?? 0);
      const notesAfter = z.coerce.number().int().nonnegative().catch(0).parse(req.query.notesAfter ?? 0);
      const points = await db
        .selectFrom('live_points')
        .select(['t', 'lat', 'lon'])
        .where('space', '=', space)
        .where('search_id', '=', search.search_id)
        .where('t', '>', after)
        .orderBy('t')
        .limit(MAX_LIVE_POINTS_READ)
        .execute();
      const notes = await db
        .selectFrom('live_notes')
        .select(['seq', 'note_id', 'author', 'json'])
        .where('space', '=', space)
        .where('search_id', '=', search.search_id)
        .where('seq', '>', notesAfter)
        .orderBy('seq')
        .execute();
      res.json({
        search: toLiveSearch(search, req.user.id),
        points: points.map((p) => ({ t: Number(p.t), lat: Number(p.lat), lon: Number(p.lon) })),
        notes: notes.map((n) => ({ seq: Number(n.seq), id: n.note_id, author: n.author, json: n.json })),
      });
    })
  );

  /** Note d'un membre de l'équipe (coach) sur la recherche en cours ; renvoyée une seconde fois, elle est ignorée. */
  app.post(
    '/spaces/:space/live/:searchId/notes',
    ...authed(async (req, res) => {
      const space = await spaceOf(req);
      const search = await liveSearch(space, req.params.searchId);
      const { id, json } = liveNoteSchema.parse(req.body);
      await db
        .insertInto('live_notes')
        .ignore()
        .values({ space, search_id: search.search_id, note_id: id, author: req.user.name, json })
        .execute();
      res.status(201).json({ id });
    })
  );

  /** Recherches en direct de plus de 2 jours : effacées (elles sont dans la sauvegarde). */
  async function purgeOldLive() {
    const old = await db
      .selectFrom('live_searches')
      .select(['space', 'search_id'])
      .where('updated_at', '<', new Date(Date.now() - LIVE_KEEP_HOURS * 3_600_000))
      .limit(100)
      .execute();
    for (const row of old) await deleteLive(row.space, row.search_id);
  }

  /** Données en direct d'une recherche, ou de tout l'espace sans [searchId]. */
  async function deleteLive(space, searchId) {
    for (const table of ['live_points', 'live_notes', 'live_searches']) {
      let query = db.deleteFrom(table).where('space', '=', space);
      if (searchId) query = query.where('search_id', '=', searchId);
      await query.execute();
    }
  }

  // ---------- Signaler un problème ----------
  // Ouvert à tous (sans compte) : le signalement devient un ticket GitHub du dépôt de l'appli, public. On n'y met
  // donc rien qui identifie la personne (ni compte, ni email, ni adresse IP) : seulement son texte, la version de
  // l'appli et le modèle du téléphone, et la capture d'écran si elle en joint une.

  app.post(
    '/feedback',
    feedbackLimiter,
    wrap(async (req, res) => {
      if (!github) throw new HttpError(503, 'Signalement indisponible pour le moment, réessaie plus tard.');
      const report = feedbackSchema.parse(req.body);
      let screenshotUrl = null;
      if (report.screenshot) {
        const image = decodeImage(report.screenshot);
        if (!image) throw new HttpError(400, 'Capture d’écran illisible (JPEG ou PNG attendu).');
        const id = crypto.randomBytes(16).toString('hex');
        await db.insertInto('feedback_screenshots').values({ id, mime: image.mime, data: image.data }).execute();
        screenshotUrl = `${req.protocol}://${req.get('host')}/feedback/screenshots/${id}`;
      }
      let issue;
      try {
        issue = await github.createIssue({
          title: `[${report.category === 'bug' ? 'Bug' : 'Suggestion'}] ${report.title}`,
          body: feedbackBody(report, screenshotUrl),
          labels: [report.category === 'bug' ? 'bug' : 'enhancement', 'signalement-appli'],
        });
      } catch (err) {
        // Pas de ticket : la capture ne sert à rien, elle n'est pas gardée.
        if (screenshotUrl) await db.deleteFrom('feedback_screenshots').where('id', '=', screenshotUrl.split('/').pop()).execute();
        console.error('Signalement non envoyé :', err.message);
        throw new HttpError(502, 'Envoi du signalement impossible pour le moment, réessaie plus tard.');
      }
      res.status(201).json({ number: issue.number, url: issue.html_url });
    })
  );

  app.get(
    '/feedback/screenshots/:id',
    wrap(async (req, res) => {
      const id = z.string().regex(/^[0-9a-f]{32}$/).safeParse(req.params.id);
      if (!id.success) throw new HttpError(404, 'Introuvable.');
      const row = await db.selectFrom('feedback_screenshots').select(['mime', 'data']).where('id', '=', id.data).executeTakeFirst();
      if (!row) throw new HttpError(404, 'Introuvable.');
      res.set('Content-Type', row.mime).set('Cache-Control', 'public, max-age=31536000, immutable').send(row.data);
    })
  );

  // ---------- Erreurs ----------

  app.use((_req, _res, next) => next(new HttpError(404, 'Introuvable.')));
  // eslint-disable-next-line no-unused-vars
  app.use((err, _req, res, _next) => {
    if (err instanceof z.ZodError) return res.status(400).json({ error: 'Requête invalide.' });
    if (err.type === 'entity.too.large') return res.status(413).json({ error: 'Envoi trop volumineux.' });
    if (err instanceof HttpError) return res.status(err.status).json({ error: err.message });
    console.error(err);
    res.status(500).json({ error: 'Erreur du serveur.' });
  });

  // ---------- Outils ----------

  async function requireMember(userId, teamId) {
    const row = await db
      .selectFrom('team_members')
      .select('team_id')
      .where('team_id', '=', String(teamId))
      .where('user_id', '=', userId)
      .executeTakeFirst();
    if (!row) throw new HttpError(404, 'Introuvable.');
  }

  async function loadTeam(teamId) {
    const team = await db.selectFrom('teams').select(['id', 'name', 'owner_id']).where('id', '=', teamId).executeTakeFirst();
    if (!team) return null;
    const members = await db
      .selectFrom('team_members as m')
      .innerJoin('users as u', 'u.id', 'm.user_id')
      .select(['u.id', 'u.name'])
      .where('m.team_id', '=', teamId)
      .orderBy('m.joined_at')
      .execute();
    return {
      id: team.id,
      name: team.name,
      ownerId: String(team.owner_id),
      members: Object.fromEntries(members.map((m) => [String(m.id), m.name])),
    };
  }

  async function teamsOf(userId) {
    const rows = await db
      .selectFrom('team_members')
      .select('team_id')
      .where('user_id', '=', userId)
      .orderBy('joined_at')
      .execute();
    return Promise.all(rows.map((r) => loadTeam(r.team_id)));
  }

  /** Dernier membre parti : l'équipe et tout ce qui y a été partagé sont supprimés. */
  async function leaveTeam(userId, teamId) {
    await db.deleteFrom('team_members').where('team_id', '=', teamId).where('user_id', '=', userId).execute();
    const { count } = await db
      .selectFrom('team_members')
      .select((eb) => eb.fn.countAll().as('count'))
      .where('team_id', '=', teamId)
      .executeTakeFirstOrThrow();
    if (Number(count) === 0) {
      await db.deleteFrom('items').where('space', '=', `t:${teamId}`).execute();
      await deleteLive(`t:${teamId}`);
      await db.deleteFrom('teams').where('id', '=', teamId).execute();
    }
  }

  return app;
}

function publicUser(user) {
  return { id: String(user.id), email: user.email, name: user.name };
}

/** Recherche en direct telle que les membres la voient ; [mine] : lancée par celui qui demande. */
function toLiveSearch(row, userId) {
  return {
    id: row.search_id,
    dogName: row.dog_name,
    handlerName: row.handler_name,
    startedAt: Number(row.started_at),
    trailId: row.trail_id,
    ended: Boolean(row.ended),
    mine: Number(row.user_id) === Number(userId),
    updatedAt: new Date(row.updated_at).toISOString(),
  };
}

function toItem(row) {
  return {
    kind: row.kind,
    id: row.item_id,
    updatedAt: Number(row.updated_at),
    deleted: Boolean(row.deleted),
    json: row.deleted ? null : row.json,
  };
}

module.exports = { createApp };
