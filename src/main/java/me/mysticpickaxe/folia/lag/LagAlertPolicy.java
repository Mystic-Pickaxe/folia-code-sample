package me.mysticpickaxe.folia.lag;

final class LagAlertPolicy {
    private int lowSamples;
    private long nextAlertAt;

    boolean shouldAlert(double tps, double threshold, int requiredSamples, long nowMillis, long cooldownMillis) {
        if (!Double.isFinite(tps) || tps <= 0 || tps >= threshold) {
            lowSamples = 0;
            return false;
        }
        lowSamples = Math.min(requiredSamples, lowSamples + 1);
        if (lowSamples < requiredSamples || nowMillis < nextAlertAt) return false;
        nextAlertAt = nowMillis + cooldownMillis;
        lowSamples = 0;
        return true;
    }
}
