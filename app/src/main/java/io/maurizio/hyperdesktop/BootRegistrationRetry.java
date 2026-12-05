package io.maurizio.hyperdesktop;

/**
 * Politica di ritentativo per la registrazione del ricevitore a fine avvio.
 *
 * <p>Il polling di {@code sys.boot_completed} parte presto e, se il boot e' lento,
 * puo' esaurire i tentativi prima che il sistema sia pronto. Questa classe tiene
 * solo la <em>politica</em> (nessuna dipendenza Android, nessun Handler, nessun
 * timer): il chiamante esegue il tentativo e poi chiede qui quanto aspettare.
 *
 * <pre>
 *   long afterAttempt(boolean registered);  // 0 = nessun altro tentativo
 *   boolean enteringSlowMode();             // true solo subito dopo il fallimento #60
 *   void reset();                           // torna allo stato iniziale
 * </pre>
 *
 * Regole:
 * <ul>
 *   <li>tentativo riuscito ({@code registered == true}) -&gt; {@code 0}: il ciclo si ferma
 *       e il contatore torna a zero (lo stato e' come all'inizio);</li>
 *   <li>fallimenti 1..59 -&gt; {@code 10_000} ms (ritentativo fitto, come prima);</li>
 *   <li>fallimento 60 e tutti i successivi -&gt; {@code 60_000} ms, per sempre: il
 *       contatore si satura a 60 e non si esaurisce piu' (niente cutoff);</li>
 *   <li>{@link #enteringSlowMode()} e' vero una volta sola, alla transizione al modo
 *       lento (fallimento #60), falso in tutti gli altri casi.</li>
 * </ul>
 *
 * Classe immutabile nell'API ma con stato interno; non thread-safe: va usata dal
 * solo thread che esegue i tentativi (lo stesso dell'Handler).
 */
final class BootRegistrationRetry {

    /** Intervallo fra tentativi durante il boot normale. */
    static final long FAST_DELAY_MS = 10_000L;
    /** Intervallo fra tentativi quando il boot e' molto lento. */
    static final long SLOW_DELAY_MS = 60_000L;
    /** Numero di fallimenti dopo il quale si passa al modo lento (e il contatore si satura). */
    static final int SLOW_MODE_AFTER_FAILURES = 60;

    /** Fallimenti consecutivi, saturato a {@link #SLOW_MODE_AFTER_FAILURES}. */
    private int failures;
    /** Vero solo per la prima chiamata dopo il fallimento che ha fatto scattare il modo lento. */
    private boolean slowModeJustEntered;

    /**
     * Registra l'esito di un tentativo e restituisce il ritardo prima del prossimo.
     *
     * @param registered {@code true} se la registrazione e' riuscita
     * @return {@code 0} se non serve un altro tentativo, altrimenti il ritardo in ms
     */
    long afterAttempt(boolean registered) {
        if (registered) {
            reset();
            return 0L;
        }
        boolean wasFast = failures < SLOW_MODE_AFTER_FAILURES;
        if (wasFast) {
            failures++;
        }
        // Il flag scatta solo alla transizione (fallimento #60), non a ogni errore successivo.
        slowModeJustEntered = wasFast && failures == SLOW_MODE_AFTER_FAILURES;
        return failures < SLOW_MODE_AFTER_FAILURES ? FAST_DELAY_MS : SLOW_DELAY_MS;
    }

    /**
     * Vero solo subito dopo il fallimento #60: serve a loggare una volta sola il
     * passaggio al modo lento. Il flag e' "usa e getta": la lettura lo consuma, quindi
     * ogni chiamata successiva (e ogni successo) restituisce {@code false}.
     */
    boolean enteringSlowMode() {
        boolean entered = slowModeJustEntered;
        slowModeJustEntered = false;
        return entered;
    }

    /** Riporta la politica allo stato iniziale (nessun fallimento, nessun avviso pendente). */
    void reset() {
        failures = 0;
        slowModeJustEntered = false;
    }

    /** Fallimenti consecutivi contati finora (saturato a 60). Solo per diagnostica e test. */
    int failures() {
        return failures;
    }
}
