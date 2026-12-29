This policy covers the website recommendosu.com (the "site"), which yoshi0428 runs. It tells what the site stores, why, for how long, and how to have it removed.

The Discord bot has its own [Privacy Policy](https://github.com/yoshi0428/recommendosu/blob/main/bot/PRIVACY_POLICY.md).

## What the site stores

| What | When | How long |
| --- | --- | --- |
| Your login session: a random session ID and your osu! player ID | You log in | Until you log out. A session stops working after 30 days. The expired entry stays on the server until that session is used again or the operator deletes it |
| The osu! access token and refresh token (keys that osu! gives the site for your account) | You log in | Deleted together with your login session |
| The public top and recent scores of a player | You run the recommender for that player, or the site looks for plays after a click (see "Clicks and previews") | Kept, and refreshed later |
| Your public play history: each map that you played, with its play count | You run the recommender for your own account | Kept, and updated at most once a day while you use the site |
| Your saved filter presets: your osu! player ID, preset names, filter settings, and creation/update times | You save a filter preset | Kept on the server (with a local copy in your browser) until you delete the preset |
| Your dismissed beatmaps: your osu! player ID and the beatmap IDs you marked "Not interested" | You dismiss a recommendation | Kept until you undo the dismissal or click "Reset dismissed" in Advanced Settings |
| Clicks, previews, and dismissals (see below) | You click a recommendation, play its audio preview, open a map/download link, or dismiss/undo a map | Kept |
| Your latest list of recommendations | You run the recommender | In memory, for 30 minutes after your last use or until your next run |
| Server logs. They can include your IP address, your browser type, the pages that you request, and osu! player IDs | You use the site | Until the logs are overwritten or deleted. No fixed period applies |

## Your osu! login

You log in on the osu! website, so this site never sees your osu! password. The site uses the login to know your player ID and to read your public scores. It does not change anything on your osu! account.

## Scores and play history

The site gets scores from the osu! API to make recommendations. These scores are already public on osu!. You can also run the recommender for another player. Then, the site stores the public scores of that player too.

Your play history lets the site hide maps that you already played. The site does not store the play history of a different player that you look up. The Discord bot uses the same database of scores and play history.

## Clicks, previews, and dismissals

The site stores an event when you do one of these things:

- You click the row of a recommendation.
- The audio preview of a recommendation starts.
- You open the osu! page or `.osz` download link of a recommendation.
- You dismiss a recommendation ("Not interested") or undo a dismissal.

Each event holds your player ID, the player of the recommendations, the time, the map, its mods, its position and its recommendation score.

For non-dismiss events, the site then looks for a play of that map by you in the next 7 days. It uses the scores that it stores. Approximately 20 hours after an event, it also gets your recent public scores from osu!, even if you do not use the site then. If it finds a play, it stores the time, the mods and the rank with the event. This data shows which recommendations are good, and it is used to improve the recommender.

## Cookies and browser storage

- The `session_id` cookie keeps you logged in for at most 30 days. The site needs it.
- Your browser stores the volume of the audio preview until you clear it.
- Your browser keeps a local cache of your saved filter presets (names, filter settings and creation times) alongside the copy synced to your account on the server.
- If a page does not load, your browser stores a marker for that tab. The marker stops endless reloads.

The site has no advertising cookies and no third-party analytics.

## How the data is used

The data is used to log you in, to sync your presets and dismissed maps, to make recommendations, to improve them, and to fix problems. The data is not sold. It is not used for advertising.

From time to time, the operator may also publish a sanitized snapshot of the runtime database (`app.public.db`) for reproducible recommender evaluation and research. Before release, `catalog/censor_app_db.py` deletes all login sessions, osu! OAuth tokens and states, Discord links, and saved presets, replaces `player_id`, `for_player_id`, `score_id`, and `recommendation_id` across stored scores, play history, dismissals, and feedback events with synthetic IDs, and runs `VACUUM` so deleted rows do not remain in free database pages.

## Who else receives data

- osu! (ppy Pty Ltd): the site sends player IDs and login data to the osu! API. Your browser loads map covers and audio previews directly from osu! servers. Thus, osu! receives your IP address. See the [osu! privacy policy](https://osu.ppy.sh/legal/en/Privacy).
- Beatmap download mirrors (`osu.direct` and `beatconnect.io`): if you click a direct `.osz` download button or its fallback link, your browser requests the file directly from that mirror, and that mirror's privacy policy applies.
- Layer7: this hosting company provides the server that runs the site. All the data in the table above is on that server.
- Links: if you open a link to another site, the policy of that site applies.

## Removing your data

- To delete your current login session and its osu! tokens from the server, log out. This does not end your sessions on other devices.
- To remove saved filter presets from both the server and your browser, delete them from the preset bar.
- To clear your dismissed beatmaps from the server, click "Reset dismissed" in Advanced Settings -> Basic Options.
- To stop the access of the site to your osu! account, remove the app in your osu! account settings.
- To have other data removed, use the contacts below. This includes scores, play history, clicks, previews, dismissals, and log entries. You can also ask which data the site stores about you.
- If someone runs the recommender for your account later, the site gets your public scores again.
- Removing your data deletes it from the live server and excludes it from future sanitized snapshots, though already-published pseudonymized snapshots cannot be traced back to your osu! account.

## Children

The site is not for children under 13. Obey the minimum age that osu! sets too.

## Changes to this policy

When this policy changes, this page and its date change too. The earlier versions are in the history of the [repository](https://github.com/yoshi0428/recommendosu).
