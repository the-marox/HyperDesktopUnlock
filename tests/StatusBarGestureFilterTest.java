package io.maurizio.hyperdesktop;

import static io.maurizio.hyperdesktop.StatusBarGestureFilter.*;

/**
 * Test JVM standalone per {@code StatusBarGestureFilter}.
 * Exit code 0 = tutte le asserzioni passate, 1 = fallimento.
 */
public final class StatusBarGestureFilterTest {

    private static int checks, failures;

    public static void main(String[] args) {
        StatusBarGestureFilter f = new StatusBarGestureFilter();
        int bar = 120;

        // gesto che parte dalla barra del monitor: tutto scartato fino a UP
        check(f.skip(2, ACTION_DOWN, 30, bar), "down nella barra");
        check(f.skip(2, ACTION_MOVE, 600, bar), "move del gesto della barra, anche fuori");
        check(f.skip(2, ACTION_UP, 900, bar), "up del gesto della barra");
        check(!f.skip(2, ACTION_MOVE, 600, bar), "dopo UP il gesto e' finito");

        // gesto normale sulle finestre: passa
        check(!f.skip(2, ACTION_DOWN, 500, bar), "down sotto la barra");
        check(!f.skip(2, ACTION_MOVE, 10, bar), "move che entra nella barra: passa");
        check(!f.skip(2, ACTION_UP, 10, bar), "up del gesto normale");

        // CANCEL chiude il gesto
        check(f.skip(2, ACTION_DOWN, 0, bar), "down a y=0");
        check(f.skip(2, ACTION_CANCEL, 0, bar), "cancel del gesto della barra");
        check(!f.skip(2, ACTION_DOWN, 300, bar), "nuovo gesto normale dopo cancel");
        f.skip(2, ACTION_UP, 300, bar);

        // hover: passa sempre
        check(!f.skip(2, ACTION_HOVER_MOVE, 50, bar), "hover nella barra");
        check(!f.skip(2, ACTION_HOVER_EXIT, 50, bar), "uscita del mouse nella barra");
        check(!f.skip(2, ACTION_HOVER_MOVE, 500, bar), "hover sotto la barra");

        // telefono mai filtrato, barra sconosciuta = niente filtro
        check(!f.skip(0, ACTION_DOWN, 10, bar), "telefono");
        check(!f.skip(2, ACTION_DOWN, 10, 0), "barra sconosciuta");
        f.skip(2, ACTION_UP, 10, 0);

        // display indipendenti e reset
        check(f.skip(3, ACTION_DOWN, 10, bar), "down barra display 3");
        check(!f.skip(2, ACTION_MOVE, 10, bar), "display 2 non toccato");
        f.reset(3);
        check(!f.skip(3, ACTION_MOVE, 10, bar), "reset display 3");
        check(!f.skip(99, ACTION_DOWN, 10, bar), "display fuori intervallo");

        System.out.println(checks + " checks, " + failures + " failures");
        System.exit(failures == 0 ? 0 : 1);
    }

    private static void check(boolean ok, String what) {
        checks++;
        if (!ok) { failures++; System.out.println("FAIL: " + what); }
    }
}
