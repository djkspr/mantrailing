// Captures d'écran jointes aux signalements de problème envoyés depuis l'appli : le ticket GitHub (public) en
// affiche l'image par son adresse, un identifiant aléatoire impossible à deviner.

exports.up = async function (knex) {
  await knex.schema.createTable('feedback_screenshots', (t) => {
    t.string('id', 32).primary();
    t.string('mime', 20).notNullable();
    t.specificType('data', 'MEDIUMBLOB').notNullable();
    t.datetime('created_at').notNullable().defaultTo(knex.fn.now());
  });
};

exports.down = async function (knex) {
  await knex.schema.dropTableIfExists('feedback_screenshots');
};
