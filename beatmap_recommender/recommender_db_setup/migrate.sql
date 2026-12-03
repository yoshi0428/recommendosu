ATTACH '/home/yoshi0428/PycharmProjects/osu-predict/beatmap_recommender/dummy.db' AS target_db;

-- Do not use BEGIN TRANSACTION here... an implicit one is already active
INSERT OR REPLACE INTO target_db.scores SELECT * FROM main.scores;
INSERT OR REPLACE INTO target_db.played_beatmaps SELECT * FROM main.played_beatmaps;
INSERT OR REPLACE INTO target_db.played_beatmaps_sync SELECT * FROM main.played_beatmaps_sync;

-- Force the active implicit transaction to write to disk and clear the lock
COMMIT;

-- Now the database can safely be detached
DETACH DATABASE target_db;