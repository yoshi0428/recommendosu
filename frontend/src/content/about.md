\
An osu! beatmap recommender that I wrote to apply all my knowledge from my Computer Science bachelors. It initially started because someone in my MapleStory guild talked about one of his friends using a recommender to find beatmaps (if you see this Ken, what's up 👀). I was looking for a bigger scale project to complete by myself that somewhat involved ML/DL.

This [project](https://github.com/yoshi0428/recommendosu) uses Python with FastAPI for the backend, SQLite for the database, and react-bootstrap for the frontend. It is currently deployed on this website using a VPS and Docker Compose.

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

Recommendations primarily prioritize maps that are similar to your existing plays, while also considering the types of tournament categories you tend to play. Difficulty provides a smaller adjustment to help keep recommendations near your demonstrated ability, while mod preferences have a small influence on the final ranking.

**Weights:** 50% content similarity --- 25% difficulty --- 20% NM1-5 category match --- 5% mod preference

To look for maps worth more PP, set a minimum PP filter. Without star rating filters, a minimum PP also lifts the automatic star rating ceiling, so harder maps that reach it can appear.

The **NM1-5 classifier** estimates the tournament category characteristics of each beatmap and compares them with the player's category preferences. These preferences are derived from past plays, taking into account factors such as recency, top-play performance, and PP performance.

For each candidate, the recommendation system compares the player's category preferences against the classifier's precomputed classification probabilities of the beatmap's NM variant. The resulting similarity contributes to the final recommendation score.

Since the classification is based on the base beatmap rather than a specific modded variant, this signal can still influence recommendations when the final recommended variant uses mods.

## Difficulty Profile

The difficulty score measures how closely a recommended map matches the difficulty characteristics of your played maps. It considers **Star Rating (SR), Approach Rate (AR), Overall Difficulty (OD), and BPM**. The difficulty score is then combined with content similarity and other recommendation signals according to the weights above.

### Difficulty Feature Weights

Each characteristic is standardized relative to your demonstrated difficulty profile, then combined into a weighted distance. Maps closer to your profile receive a higher difficulty score, while maps farther away receive a lower score.

**Weights:** SR 4.0 --- AR 1.5 --- OD 1.0 --- BPM 0.5

### Difficulty Standard Deviation Floors

To prevent unusually small variations from having an outsized effect on the score, each feature also has a minimum standard-deviation threshold.

**Threshold values:** SR 0.35 --- AR 0.50 --- OD 0.50 --- BPM 15

The recommender also applies a **minimum/maximum difficulty threshold** based on your demonstrated Star Rating. This prevents content similarity from causing recommendations to fall substantially below/above your demonstrated difficulty level. Star rating and PP filters can change this threshold (see Tips).

## Mod Preferences

Your mod preferences are inferred from the mod combinations in your recorded plays. Each play contributes a weighted amount based on whether it is a top play or a recent play, with higher-PP plays receiving a small additional contribution.

**Source weights:** Top plays 3.0x --- Recent plays 1.0x

Top plays receive more weight because they may provide stronger evidence of the mod combinations you tend to choose for your strongest performances. Plays that appear in both the top and recent collections are counted only once as top plays.

PP also provides a small additional weighting factor. Higher-PP plays receive slightly more influence, with diminishing returns so that extremely high-PP scores do not dominate the preference profile.

**Score weight:** `[TOP_WEIGHT or RECENT_WEIGHT] * (1 + PP_WEIGHT * sqrt(PP) / 10)`

After the weighted preferences are calculated, they are log-transformed and normalized so that your most preferred mod combination has a preference value of 1.0. These normalized preferences are then used as one of the signals when ranking recommendations.

## Ability Profile

Your difficulty profile is built from your recorded plays, with each play contributing a different amount of weight when estimating your demonstrated difficulty. Recent plays are given more importance because they are possibly a better indicator of your current ability.

A play's weight is determined by three factors: **recency, score source, and PP**. The recency component uses a 30-day half-life, meaning a play contributes half as much after 30 days, one quarter as much after 60 days, and so on.

**Source weights:** Top plays 1.0x --- Recent plays 2.0x

Plays that appear in both collections are treated as recent plays rather than being counted twice. Higher-PP plays also receive slightly more weight when estimating ability. This provides a small additional emphasis on stronger performances without allowing PP to dominate the profile.

**PP influence:** `1 + ABILITY_PP_WEIGHT * sqrt(PP) / 10`
