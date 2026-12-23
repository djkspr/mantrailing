# Consignes pour les agents

## Flux : du poste à la prod

GitHub (`main`) est la seule source du code testé et déployé (détails : server/README.md, « Flux : du poste à la prod ») :

1. coder, commiter ;
2. lancer localement les tests liés au changement ;
3. si c'est vert : `git pull --rebase`, puis `git push` ;
4. Jenkins teste chaque push sur la machine de test et pose l'étiquette « testée » sur GitHub si tout est vert ;
   suivre le passage avec `npm run test:remote` (dans `server/` ; `-- android` pour l'appli) ;
   - si c'est rouge : corriger seul, pousser la correction, puis prévenir les autres agents qui travaillent sur ce
     dépôt (ListAgents, puis SendMessage) de faire `git pull` ;
5. Jenkins déploie seul la version testée aux créneaux 8 h, 12 h, 16 h et 20 h : ne pas déployer à la main sans
   demande de l'utilisateur.
