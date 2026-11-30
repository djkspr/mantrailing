// Recherches suivies en direct par l'équipe (mode coach) : la recherche en cours, les positions du chien envoyées
// au fil de l'eau par le téléphone du maître-chien, et les notes du coach. Données éphémères : effacées après 2 jours.

exports.up = async function (knex) {
  await knex.schema.createTable('live_searches', (t) => {
    t.string('space', 24).notNullable();
    t.string('search_id', 64).notNullable();
    t.bigInteger('user_id').unsigned().notNullable().references('id').inTable('users').onDelete('CASCADE');
    t.string('dog_name', 60).notNullable();
    t.string('handler_name', 100).notNullable();
    t.bigInteger('started_at').notNullable();
    t.string('trail_id', 64).nullable();
    t.boolean('ended').notNullable().defaultTo(false);
    t.datetime('updated_at').notNullable().defaultTo(knex.fn.now());
    t.primary(['space', 'search_id']);
    t.index(['updated_at']);
  });

  // Positions du chien (secondes epoch) ; une position par seconde au plus.
  await knex.schema.createTable('live_points', (t) => {
    t.string('space', 24).notNullable();
    t.string('search_id', 64).notNullable();
    t.bigInteger('t').notNullable();
    t.double('lat').notNullable();
    t.double('lon').notNullable();
    t.primary(['space', 'search_id', 't']);
  });

  // Notes du coach ; seq : ordre d'arrivée, curseur de réception du téléphone du maître-chien.
  await knex.schema.createTable('live_notes', (t) => {
    t.bigIncrements('seq').unsigned().primary();
    t.string('space', 24).notNullable();
    t.string('search_id', 64).notNullable();
    t.string('note_id', 64).notNullable();
    t.string('author', 100).notNullable();
    t.text('json').notNullable();
    t.datetime('created_at').notNullable().defaultTo(knex.fn.now());
    t.unique(['space', 'search_id', 'note_id']);
    t.index(['space', 'search_id', 'seq']);
  });
};

exports.down = async function (knex) {
  for (const table of ['live_notes', 'live_points', 'live_searches']) {
    await knex.schema.dropTableIfExists(table);
  }
};
