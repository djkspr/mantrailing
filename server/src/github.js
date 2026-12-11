'use strict';

/**
 * Tickets GitHub des signalements envoyés depuis l'appli. [token] : jeton à accès fin, limité au dépôt de l'appli
 * avec le seul droit « Issues : lecture et écriture » (GITHUB_TOKEN du .env du serveur, jamais dans le dépôt).
 */
function createGithubIssues({ token, repo, fetchImpl = fetch }) {
  return {
    async createIssue({ title, body, labels }) {
      const res = await fetchImpl(`https://api.github.com/repos/${repo}/issues`, {
        method: 'POST',
        headers: {
          Authorization: `Bearer ${token}`,
          Accept: 'application/vnd.github+json',
          'X-GitHub-Api-Version': '2022-11-28',
          'User-Agent': 'mantrailing-api',
          'Content-Type': 'application/json',
        },
        body: JSON.stringify({ title, body, labels }),
      });
      if (!res.ok) {
        const text = await res.text();
        console.error(`Signalement : GitHub a répondu ${res.status} ${text.slice(0, 300)}`);
        throw new Error(`GitHub ${res.status}`);
      }
      const issue = await res.json();
      return { number: issue.number, html_url: issue.html_url };
    },
  };
}

module.exports = { createGithubIssues };
