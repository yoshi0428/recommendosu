\
An osu! beatmap recommender that I wrote to apply all my knowledge from my Computer Science bachelors. It initially started because someone in my MapleStory guild talked about one of his friends using a recommender to find beatmaps (if you see this Ken, what's up 👀). I was looking for a bigger scale project to complete by myself that somewhat involved ML/DL.

This [project](https://github.com/yoshi0428/recommendosu) uses Java with Spring Boot for the backend, SQLite for the database, React with react-bootstrap for the frontend, and Python for the offline beatmap classifier. It is currently deployed on this website using a VPS and Docker Compose.

If you need to contact me, do it via [yoshi0428](https://osu.ppy.sh/users/10961031) at osu!pm or `yoshiekn` on Discord.

I've also made a Discord server [here](https://discord.gg/Dh4TzKGGB7).

Before you use the site, please read the [Terms of Service](/terms) and the [Privacy Policy](/privacy). The Privacy Policy tells what data the site stores and how to have it removed.

## Tips

You can exclude mods by clicking the checkbox twice for a minus sign. The unchecked mods will be part of mod combinations that may get recommended.

You can also check multiple mods for the same combinatorial effect.

Checking a single mod will result in only being recommended that single mod.

If you need an exact mod combination, turn on the "Exact combination" toggle in Advanced.

Setting a minimum star rating without setting a maximum star rating will set the maximum star rating to infinity.

Setting a maximum star rating without setting a minimum star rating will set the minimum star rating to 0.

Setting either star rating filter replaces the automatic difficulty threshold based on your demonstrated Star Rating.

Setting a minimum PP without setting a star rating filter will set the maximum star rating to infinity, so harder maps that reach your PP target can still be recommended. The minimum difficulty threshold still applies.

## How Recommendations Are Ranked

Every candidate map is scored by combining four signals from your top and recent plays:

**Default weights:** 50% content similarity --- 20% difficulty match --- 20% NM1-5 skill match --- 10% mod preference

Failed plays are ignored when building your profile, though they still count as played when hiding maps you've already played.

To look for maps worth more PP, set a minimum PP filter. Without star rating filters, a minimum PP also lifts the automatic star rating ceiling, so harder maps that reach your target can still appear.

## Content Similarity

Content similarity compares every osu!standard map in the catalog against your played maps using each map's NoMod stats: **Star Rating, BPM, length, object count, AR, OD, CS, and aim/speed/accuracy PP**. Extreme outlier maps (like gimmick or loved maps with unusual BPM) are capped during scaling so normal maps still compare cleanly.

Each candidate keeps its closest match to one of your plays, so a map only needs to look like something you already enjoy rather than your overall average.

## Difficulty Profile

The difficulty score measures how closely a candidate's mod-adjusted stats match your demonstrated **Star Rating (SR), Approach Rate (AR), Overall Difficulty (OD), and BPM**. Maps closer to your comfort zone score higher, while maps farther away fall off smoothly.

- **Feature weights:** SR 4.0 --- AR 1.5 --- OD 1.0 --- BPM 0.5
- **Minimum spread (std floors):** SR 0.35 --- AR 0.50 --- OD 0.50 --- BPM 15 (prevents narrow habits, like playing almost only AR 9, from penalizing nearby maps too harshly).

The recommender also applies an **automatic Star Rating window** around your demonstrated SR so content similarity doesn't pull in maps far below or above your level. Star rating and PP filters can override or widen this window (see Tips).

## Ability Profile

Your difficulty profile and skill preferences are estimated from your recorded plays, weighted by three factors:

- **Recency:** Uses a 30-day half-life, so a play counts half as much after 30 days, a quarter as much after 60 days, and so on.
- **Source:** Recent plays count **2.0x** and top plays count **1.0x** so your current form carries more weight. Plays that appear in both lists are counted once as top plays.
- **PP:** Higher-PP plays carry slightly more weight with diminishing returns so a single high-PP outlier doesn't dominate. For **Star Rating** specifically, plays are also weighted relative to your highest top-play PP so low-PP passes or warm-up maps don't drag down your estimated SR.

## Tournament Skill Match (NM1-5 Classifier)

An offline ensemble classifier estimates how strongly each map's NoMod version fits the five classic tournament skill slots: **Aim (NM1), Streams (NM2), Alt (NM3), Tech (NM4), and Speed (NM5)**.

Using your ability-weighted play history, the recommender estimates your share across those five skills and boosts maps that line up with what you play most. Because classification is computed on the base beatmap, it still guides modded recommendations too.

## Mod Preferences

Your mod affinity is inferred from the mod combinations in your non-failed plays (with Nightcore counted alongside DoubleTime):

- **Source weights:** Top plays **3.0x** --- Recent plays **1.0x** (plays in both lists count once as top plays).
- **PP:** Higher-PP plays contribute slightly more, with diminishing returns.

Raw totals are log-compressed and scaled so your most played mod combination scores `1.0`, while secondary mods you play occasionally still get meaningful credit instead of dropping to zero.
