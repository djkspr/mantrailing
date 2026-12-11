// Tables de la base, pour Kysely (vérifiées par l'éditeur dans les fichiers JS via les commentaires JSDoc).
// À tenir à jour avec les migrations (migrations/).
export interface DB {
  users: {
    id: number
    google_sub: string
    email: string | null
    name: string
    created_at: Date
  }

  sessions: {
    token_hash: string
    user_id: number
    created_at: Date
    last_used_at: Date
  }

  teams: {
    id: string
    name: string
    owner_id: number
    created_at: Date
  }

  team_members: {
    team_id: string
    user_id: number
    joined_at: Date
  }

  invites: {
    code: string
    team_id: string
    created_by: number
    expires_at: Date
  }

  /** Éléments synchronisés ; space : « u:<id utilisateur> » (perso) ou « t:<id équipe> ». */
  items: {
    space: string
    kind: string
    item_id: string
    updated_at: number
    deleted: number | boolean
    json: string | null
    seq: number
  }

  counters: {
    name: string
    value: number
  }

  /** Recherche suivie en direct par l'équipe (mode coach) ; effacée 2 jours après sa dernière mise à jour. */
  live_searches: {
    space: string
    search_id: string
    user_id: number
    dog_name: string
    handler_name: string
    started_at: number
    trail_id: string | null
    ended: number | boolean
    updated_at: Date
  }

  live_points: {
    space: string
    search_id: string
    t: number
    lat: number
    lon: number
  }

  live_notes: {
    seq: number
    space: string
    search_id: string
    note_id: string
    author: string
    json: string
    created_at: Date
  }

  feedback_screenshots: {
    id: string
    mime: string
    data: Buffer
    created_at: Date
  }
}
