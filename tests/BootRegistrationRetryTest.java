package io.maurizio.hyperdesktop;

/**
 * Test JVM standalone (nessuna dipendenza, nessun JUnit, nessun Android) per la
 * politica di ritentativo {@code io.maurizio.hyperdesktop.BootRegistrationRetry}.
 *
 * <p>Contratto verificato:
 * <pre>
 *   long afterAttempt(boolean registered);  // 0 se registered, altrimenti ritardo in ms
 *   boolean enteringSlowMode();             // true solo dopo il fallimento #60
 *   void reset();                           // stato iniziale
 * </pre>
 *
 * <p>Regole: fallimenti 1..59 -&gt; 10_000 ms; fallimento 60 e tutti i successivi -&gt;
 * 60_000 ms per sempre (contatore saturato, nessun cutoff); successo -&gt; 0 e stop;
 * {@code enteringSlowMode()} vero una volta sola, alla transizione.
 *
 * <p>Esecuzione (cmd.exe, dalla radice del repo):
 * <pre>
 *   javac -d build\retry-tests ^
 *       app\src\main\java\io\maurizio\hyperdesktop\BootRegistrationRetry.java ^
 *       tests\BootRegistrationRetryTest.java
 *   java -cp build\retry-tests io.maurizio.hyperdesktop.BootRegistrationRetryTest
 * </pre>
 * Exit code 0 = tutte le asserzioni passate, 1 = fallimento.
 */
public final class BootRegistrationRetryTest {

    private static final long FAST = 10_000L;
    private static final long SLOW = 60_000L;

    private static int checks;

    public static void main(String[] args) {
        initialDelayIsFast();
        exactBoundaryAroundSixty();
        slowModeFlagOnlyOnce();
        saturatesForever();
        lateSuccessWellPastOldCutoff();
        successStopsTheLoop();
        sustainedErrorsKeepGoing();
        resetRestoresInitialState();
        resetAfterSlowMode();
        successThenFailureStartsOver();
        System.out.println("BootRegistrationRetryTest: " + checks + " assertions passed");
    }

    // ------------------------------------------------------------------
    // confini esatti
    // ------------------------------------------------------------------

    /** Il primo tentativo fallito aspetta 10 s, non 60. */
    private static void initialDelayIsFast() {
        BootRegistrationRetry r = new BootRegistrationRetry();
        eq("failure #1 delay", FAST, r.afterAttempt(false));
        eq("failure #1 not slow mode", false, r.enteringSlowMode());
        eq("failure #1 counter", 1, r.failures());
    }

    /** 59 -> 10 s, 60 -> 60 s: il confine e' esattamente sul 60esimo fallimento. */
    private static void exactBoundaryAroundSixty() {
        BootRegistrationRetry r = new BootRegistrationRetry();
        for (int i = 1; i <= 59; i++) {
            eq("failure #" + i + " delay", FAST, r.afterAttempt(false));
            eq("failure #" + i + " not slow", false, r.enteringSlowMode());
        }
        eq("counter at 59", 59, r.failures());
        eq("failure #60 delay", SLOW, r.afterAttempt(false));
        eq("failure #60 counter", 60, r.failures());
    }

    /** Il flag di modo lento e' vero solo subito dopo il #60, poi si spegne. */
    private static void slowModeFlagOnlyOnce() {
        BootRegistrationRetry r = new BootRegistrationRetry();
        for (int i = 1; i <= 59; i++) {
            r.afterAttempt(false);
            eq("no slow flag before #60 (i=" + i + ")", false, r.enteringSlowMode());
        }
        r.afterAttempt(false);                       // #60
        eq("slow flag right after #60", true, r.enteringSlowMode());
        eq("slow flag consumed", false, r.enteringSlowMode());
        r.afterAttempt(false);                       // #61
        eq("no slow flag after #61", false, r.enteringSlowMode());
        r.afterAttempt(false);                       // #62
        eq("no slow flag after #62", false, r.enteringSlowMode());
    }

    /** Dal #60 in poi sempre 60 s, anche molto oltre il vecchio limite di 60 tentativi. */
    private static void saturatesForever() {
        BootRegistrationRetry r = new BootRegistrationRetry();
        for (int i = 1; i < 60; i++) r.afterAttempt(false);
        eq("failure #60 delay", SLOW, r.afterAttempt(false));
        eq("failure #60 slow flag", true, r.enteringSlowMode());
        for (int i = 61; i <= 500; i++) {
            eq("failure #" + i + " delay", SLOW, r.afterAttempt(false));
            eq("failure #" + i + " no slow flag", false, r.enteringSlowMode());
        }
        eq("counter saturated at 60", 60, r.failures());
        eq("still slow after 500", SLOW, r.afterAttempt(false));
        eq("counter still 60", 60, r.failures());
    }

    // ------------------------------------------------------------------
    // boot tardivo
    // ------------------------------------------------------------------

    /** Successo simulato molto dopo il vecchio cutoff (60 tentativi): il ciclo si chiude. */
    private static void lateSuccessWellPastOldCutoff() {
        BootRegistrationRetry r = new BootRegistrationRetry();
        // 200 fallimenti: ben oltre i 60 del vecchio MAX_ATTEMPTS.
        for (int i = 1; i <= 200; i++) r.afterAttempt(false);
        eq("late success returns 0", 0L, r.afterAttempt(true));
        eq("late success clears slow flag", false, r.enteringSlowMode());
        eq("late success resets counter", 0, r.failures());
        // e resta fermo: nessun altro tentativo richiesto
        eq("no next attempt after success", 0L, r.afterAttempt(true));
    }

    /** Un successo al primo colpo non pianifica nulla. */
    private static void successStopsTheLoop() {
        BootRegistrationRetry r = new BootRegistrationRetry();
        eq("immediate success", 0L, r.afterAttempt(true));
        eq("immediate success counter", 0, r.failures());
        eq("immediate success no slow flag", false, r.enteringSlowMode());
    }

    /** Errori sostenuti: il ciclo non si ferma mai da solo, il ritardo resta 60 s. */
    private static void sustainedErrorsKeepGoing() {
        BootRegistrationRetry r = new BootRegistrationRetry();
        long last = -1;
        for (int i = 1; i <= 1000; i++) {
            last = r.afterAttempt(false);
            check("attempt #" + i + " always schedules", last > 0);
        }
        eq("sustained errors end slow", SLOW, last);
        eq("sustained errors counter", 60, r.failures());
    }

    // ------------------------------------------------------------------
    // reset
    // ------------------------------------------------------------------

    /** reset() riporta tutto allo stato iniziale: contatore e flag. */
    private static void resetRestoresInitialState() {
        BootRegistrationRetry r = new BootRegistrationRetry();
        for (int i = 1; i <= 60; i++) r.afterAttempt(false);
        eq("slow flag pending before reset", true, r.enteringSlowMode());
        r.reset();
        eq("counter after reset", 0, r.failures());
        eq("slow flag after reset", false, r.enteringSlowMode());
        eq("first failure after reset is fast", FAST, r.afterAttempt(false));
        eq("counter after reset + 1", 1, r.failures());
    }

    /** reset() da modo lento: si torna a 10 s e il #60 successivo riattiva il flag. */
    private static void resetAfterSlowMode() {
        BootRegistrationRetry r = new BootRegistrationRetry();
        for (int i = 1; i <= 100; i++) r.afterAttempt(false);
        r.reset();
        for (int i = 1; i <= 59; i++) {
            eq("post-reset failure #" + i, FAST, r.afterAttempt(false));
        }
        eq("post-reset #60", SLOW, r.afterAttempt(false));
        eq("post-reset slow flag", true, r.enteringSlowMode());
    }

    /** Successo e poi nuovi errori: si riparte da 10 s, non da 60. */
    private static void successThenFailureStartsOver() {
        BootRegistrationRetry r = new BootRegistrationRetry();
        for (int i = 1; i <= 60; i++) r.afterAttempt(false);
        eq("success", 0L, r.afterAttempt(true));
        eq("failure after success is fast", FAST, r.afterAttempt(false));
        eq("counter after success + failure", 1, r.failures());
        eq("no slow flag after success + failure", false, r.enteringSlowMode());
    }

    // ------------------------------------------------------------------
    // helper
    // ------------------------------------------------------------------

    private static void eq(String what, long expected, long actual) {
        checks++;
        if (expected != actual) {
            throw new AssertionError(what + ": expected " + expected + " but was " + actual);
        }
    }

    private static void eq(String what, boolean expected, boolean actual) {
        checks++;
        if (expected != actual) {
            throw new AssertionError(what + ": expected " + expected + " but was " + actual);
        }
    }

    private static void check(String what, boolean ok) {
        checks++;
        if (!ok) throw new AssertionError(what);
    }
}
