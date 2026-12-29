# recommendosu Discord bot: Privacy Policy

Effective: December 29, 2026

This policy covers the recommendosu Discord bot (the "bot"), which yoshi0428 runs. It tells what the bot stores about your use, why, for how long, and how to have it removed. It does not cover the recommendosu.com website.

## What the bot stores

| What | When | Where | How long |
|---|---|---|---|
| Your Discord user ID, the osu! player ID and username that you linked, and the time of the link | You run `/link` | The link database of the bot | Until you run `/unlink` (a new `/link` replaces it) |
| Your Discord user ID, the names and filter settings of your saved presets, and when they were created and updated | You run `/preset save` | The recommender database | Until you delete them with `/preset delete` (saving with the same name replaces it) |
| Your Discord user ID and the ID of your latest `/rec` or `/similar` result | You run `/rec` or `/similar` | The memory of the bot | Until you run `/unlink`, run `/rec` or `/similar` again, or the bot restarts |
| Your `/rec` or `/similar` result (the list of recommended maps), labeled with your Discord user ID | You run `/rec` or `/similar` | The memory of the recommender server | 30 minutes after your last use of it, or until your next `/rec` or `/similar` |
| The public top and recent scores of the osu! player | `/rec` or `/profile` runs for that player | The recommender database | Kept, and refreshed on later requests (see "osu! scores" below) |
| The public play history of the osu! account that you linked: each map that the account played, with its play count | You run `/rec` for the account that you linked | The recommender database | Kept, and updated at most once a day while you use `/rec` (see "osu! scores" below) |
| Server logs. They can include the osu! usernames and player IDs that `/link`, `/rec`, and `/profile` look up | Any command | Log files on the server | Until the log rotation overwrites them (the oldest entries go first) |

### osu! scores

To recommend maps or show a player profile, the bot fetches the top and recent scores of a player from the osu! API. These scores are already public on osu!. The bot stores them, so that it does not fetch them again for each request. The recommendosu.com website uses the same data. The scores are tied to the osu! player ID, not to a Discord account.

For the account that you linked only, the bot also stores its full play history from the osu! API: the list of all the maps that the account played, with their play counts. This list is also public on osu!. With it, "exclude already played" can hide all the maps that you ever played, not only your top and recent plays. The bot does not store this list for other players that someone looks up with `/rec` or `/profile`. `/link` does not check that an account belongs to you: you can link any osu! username.

## What the bot does not collect

- The content of your messages. The bot sees only the commands that you send to it.
- Server member lists, presence or activity.
- Your email, your IP address or any payment information.

## How the data is used

The data is used only to run the commands that you use:

- to remember the account that you linked for `/rec`, `/profile`, and `/similar`.
- to store, list, autocomplete and apply your saved filter presets in `/preset` and `/rec`.
- to page through your `/rec` and `/similar` results.
- to let `/classify index` and `/similar index` find a map from your last `/rec` or `/similar`.

The logs are used to fix problems.

The data is not sold. It is not used for advertising, analytics or tracking.

Because the bot shares the same runtime database (`app.db`) as the website, the operator may occasionally include de-identified public scores and play history in a sanitized research snapshot (`app.public.db`). Before any snapshot is published, all Discord user IDs, `/link` records, and `/preset` records are deleted, osu! player and score IDs are replaced with synthetic IDs, and `VACUUM` is run on the database.

## Who else receives data

- osu! (ppy Pty Ltd): the bot sends osu! usernames and player IDs to the osu! API to find players and their scores. See the [osu! privacy policy](https://osu.ppy.sh/legal/en/Privacy).
- Discord: Discord handles each command and reply. See the [Discord privacy policy](https://discord.com/privacy).

No one else receives data from the bot. In particular, the bot sends nothing to AI or analytics services. The recommendations and the classifications are calculated on the server of the bot.

## Who can see your results

The bot posts `/rec`, `/similar`, and `/profile` replies in the channel. Thus anyone who can read the channel sees those results and the osu! username or beatmap that they are for. This includes messages that tell, for example, that a player was not found or that no maps matched. Only you can see the replies to `/preset`, `/classify`, `/link`, `/unlink`, `/changelog`, and `/help`. Only you can also see the messages about mistakes in the options of a command.

## Removing your data

- Run `/unlink`. It deletes your link from the bot and forgets your latest `/rec` or `/similar`. After that, nothing can get to your cached result, and it is deleted within 30 minutes.
- Run `/preset delete` to remove any saved filter preset. `/unlink` does not delete your saved presets.
- To have anything else removed, use the contacts below. For example, log entries, saved presets, or the stored scores and play history of your osu! account. `/unlink` does not delete these. If someone later runs `/rec` or `/profile` for that account, the bot fetches its scores again. If the account is linked again, the bot also fetches its play history again.

## Children

The bot follows the minimum age requirements of Discord, and it is not for children under 13.

## Changes to this policy

Changes are made in this file, and the date above is updated. The earlier versions are in the history of the repository.

## Contact

- The recommendosu Discord server: https://discord.gg/Dh4TzKGGB7
- GitHub issues: https://github.com/yoshi0428/recommendosu/issues
- Discord DMs at yoshiekn
- osu!pm at yoshi0428
