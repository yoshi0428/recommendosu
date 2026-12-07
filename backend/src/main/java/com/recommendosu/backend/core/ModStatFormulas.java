package com.recommendosu.backend.core;

import com.recommendosu.shared.Mods;

/**
 * Exact osu!standard mod stat scaling formulas mirroring {@code catalog/db_setup/beatmap_mods.py}.
 *
 * <p>Allows {@link VariantTable} to derive mod-adjusted HP, CS, OD, AR, BPM, and length on demand
 * from per-beatmap NoMod base values instead of storing six 3.1M-element {@code float[]} columns.
 */
final class ModStatFormulas {
    static final byte FLAG_HR = 1;
    static final byte FLAG_EZ = 1 << 1;
    static final byte FLAG_DT = 1 << 2;
    static final byte FLAG_HT = 1 << 3;

    static final int DERIVED_HP = 1;
    static final int DERIVED_CS = 1 << 1;
    static final int DERIVED_OD = 1 << 2;
    static final int DERIVED_AR = 1 << 3;
    static final int DERIVED_BPM = 1 << 4;
    static final int DERIVED_LENGTH = 1 << 5;

    private static final float TOLERANCE = 1e-4f;

    private ModStatFormulas() {}

    static byte[] buildModFlags(String[] modNames) {
        byte[] flags = new byte[modNames.length];
        for (int i = 0; i < modNames.length; i++) {
            int mask = 0;
            try {
                for (String m : Mods.parseModString(modNames[i])) {
                    switch (m) {
                        case "HR" -> mask |= FLAG_HR;
                        case "EZ" -> mask |= FLAG_EZ;
                        case "DT", "NC" -> mask |= FLAG_DT;
                        case "HT" -> mask |= FLAG_HT;
                        default -> {}
                    }
                }
            } catch (IllegalArgumentException ignored) {
                // Unknown test/custom mod string: leave mask 0 so verification falls back to explicit columns if needed.
            }
            flags[i] = (byte) mask;
        }
        return flags;
    }

    static float applyHp(float base, byte flags) {
        if (Float.isNaN(base)) {
            return Float.NaN;
        }
        if ((flags & FLAG_HR) != 0) {
            return (float) Math.min(10.0, base * 1.4);
        }
        if ((flags & FLAG_EZ) != 0) {
            return base * 0.5f;
        }
        return base;
    }

    static float applyCs(float base, byte flags) {
        if (Float.isNaN(base)) {
            return Float.NaN;
        }
        if ((flags & FLAG_HR) != 0) {
            return (float) Math.min(10.0, base * 1.3);
        }
        if ((flags & FLAG_EZ) != 0) {
            return base * 0.5f;
        }
        return base;
    }

    static float applyAr(float base, byte flags) {
        if (Float.isNaN(base)) {
            return Float.NaN;
        }
        double result = base;
        if ((flags & FLAG_HR) != 0) {
            result = Math.min(10.0, result * 1.4);
        } else if ((flags & FLAG_EZ) != 0) {
            result *= 0.5;
        }
        double clock = clockRate(flags);
        if (clock == 1.0) {
            return (float) result;
        }
        double ms = result <= 5.0 ? (1800.0 - 120.0 * result) : (1200.0 - 150.0 * (result - 5.0));
        ms /= clock;
        result = ms >= 1200.0 ? (1800.0 - ms) / 120.0 : 5.0 + (1200.0 - ms) / 150.0;
        double maxVal = (flags & FLAG_DT) != 0 ? 11.0 : 10.0;
        return (float) Math.clamp(result, 0.0, maxVal);
    }

    static float applyOd(float base, byte flags) {
        if (Float.isNaN(base)) {
            return Float.NaN;
        }
        double result = base;
        if ((flags & FLAG_HR) != 0) {
            result = Math.min(10.0, result * 1.4);
        } else if ((flags & FLAG_EZ) != 0) {
            result *= 0.5;
        }
        double clock = clockRate(flags);
        if (clock == 1.0) {
            return (float) result;
        }
        double ms = (79.5 - 6.0 * result) / clock;
        result = (79.5 - ms) / 6.0;
        double maxVal = (flags & FLAG_DT) != 0 ? 11.0 : 10.0;
        return (float) Math.clamp(result, 0.0, maxVal);
    }

    static float applyBpm(float base, byte flags) {
        if (Float.isNaN(base)) {
            return Float.NaN;
        }
        double clock = clockRate(flags);
        return clock == 1.0 ? base : (float) (base * clock);
    }

    static float applyLength(float base, byte flags) {
        if (Float.isNaN(base)) {
            return Float.NaN;
        }
        double clock = clockRate(flags);
        return clock == 1.0 ? base : (float) (base / clock);
    }

    static boolean matchesFormula(
            int statBit, float[] full, float[] nmBase, int[] beatmapCodes, byte[] modCodes, byte[] modFlags
    ) {
        for (int row = 0; row < full.length; row++) {
            float expected = applyStat(statBit, nmBase[beatmapCodes[row]], modFlags[Byte.toUnsignedInt(modCodes[row])]);
            float actual = full[row];
            if (Float.isNaN(actual) != Float.isNaN(expected)) {
                return false;
            }
            if (!Float.isNaN(actual)) {
                float tol = Math.max(TOLERANCE, Math.abs(actual) * 1e-5f);
                if (Math.abs(actual - expected) > tol) {
                    return false;
                }
            }
        }
        return true;
    }

    static float applyStat(int statBit, float base, byte flags) {
        return switch (statBit) {
            case DERIVED_HP -> applyHp(base, flags);
            case DERIVED_CS -> applyCs(base, flags);
            case DERIVED_OD -> applyOd(base, flags);
            case DERIVED_AR -> applyAr(base, flags);
            case DERIVED_BPM -> applyBpm(base, flags);
            case DERIVED_LENGTH -> applyLength(base, flags);
            default -> Float.NaN;
        };
    }

    private static double clockRate(byte flags) {
        if ((flags & FLAG_DT) != 0) {
            return 1.5;
        }
        if ((flags & FLAG_HT) != 0) {
            return 0.75;
        }
        return 1.0;
    }
}
