/**
 * <b>Domain &amp; Service layer (recommendation engine).</b>
 *
 * <p>Owns the immutable beatmap catalog ({@link com.recommendosu.backend.core.VariantTable}),
 * search index, scoring math (ability, similarity, mod preferences, classifier influence, ranking),
 * and orchestration services ({@link com.recommendosu.backend.core.RecommenderService},
 * {@link com.recommendosu.backend.core.FeedbackService}, {@link com.recommendosu.backend.core.ScoreCollector}).
 *
 * <p><b>Dependencies:</b> calls {@code repository} for persistence and {@code osu} for live score
 * fetches; must not depend on {@code controller}.
 */
package com.recommendosu.backend.core;
