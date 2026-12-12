package dev.whynotac.world;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.whynotac.math.vanilla.VanillaMath;
import java.util.SplittableRandom;
import org.junit.jupiter.api.Test;

/**
 * {@link ClientEntities#lastStepExact}: where it says the last interpolation step lands every start on its target, the
 * engine's own {@code lerp(1.0, a, b)} gives {@code b} bit for bit, at the ends of both ranges and in between.
 */
class InterpolationLastStepTest {

    @Test
    void whereClaimedEveryStartLandsExactlyOnItsTarget() {
        SplittableRandom random = new SplittableRandom(20261212L);
        int claimed = 0;
        for (int i = 0; i < 200_000; i++) {
            double tx = (random.nextDouble() - 0.5) * Math.pow(2.0, random.nextInt(-8, 26));
            double x = tx + (random.nextDouble() - 0.5) * Math.pow(2.0, random.nextInt(-40, 4));
            double ra = random.nextBoolean() ? 0.0 : Math.pow(2.0, random.nextInt(-50, 2)) * random.nextDouble();
            double rb = random.nextInt(4) == 0 ? Math.pow(2.0, random.nextInt(-50, 0)) * random.nextDouble() : 0.0;
            if (!ClientEntities.lastStepExact(x, ra, tx, rb)) {
                continue;
            }
            claimed++;
            double[] starts = {x - ra, x + ra, x, Math.nextUp(x - ra), Math.nextDown(x + ra), x - ra * random.nextDouble(), x + ra * random.nextDouble()};
            double[] targets = {tx - rb, tx + rb, tx, tx - rb * random.nextDouble(), tx + rb * random.nextDouble()};
            for (double a : starts) {
                for (double b : targets) {
                    assertEquals(b, VanillaMath.lerp(1.0, a, b), () -> "a=" + a + " b=" + b);
                }
            }
        }
        assertTrue(claimed > 50_000, String.valueOf(claimed));
    }

    @Test
    void startsTooFarFromTheTargetOrAcrossZeroAreLeftToTheMargin() {
        assertTrue(ClientEntities.lastStepExact(59.31, 1.0E-13, 59.3, 0.0));
        assertTrue(ClientEntities.lastStepExact(-155.2, 0.2, -155.0, 0.0));
        assertFalse(ClientEntities.lastStepExact(0.05, 0.1, 0.02, 0.0)); // starts on both sides of zero
        assertFalse(ClientEntities.lastStepExact(0.3, 0.0, 0.1, 0.0)); // more than twice the target
        assertFalse(ClientEntities.lastStepExact(0.04, 0.0, 0.1, 0.0)); // less than half of it
        assertFalse(ClientEntities.lastStepExact(1.0E-3, 1.0E-4, 0.0, 0.0)); // a target of zero
        assertFalse(ClientEntities.lastStepExact(Double.NaN, 0.0, 1.0, 0.0));
    }
}
