package auction.core;

/** Named steps where tests can kill the JVM. Production uses {@link #NONE}. */
@FunctionalInterface
public interface CrashPoint {
    CrashPoint NONE = step -> { };

    void reached(String step);
}
