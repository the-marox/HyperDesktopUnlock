package io.maurizio.hyperdesktop;

import static io.maurizio.hyperdesktop.NotificationDisplay.*;

/**
 * Test JVM standalone per {@code NotificationDisplay}.
 * Exit code 0 = tutte le asserzioni passate, 1 = fallimento.
 */
public final class NotificationDisplayTest {

    private static int checks, failures;

    public static void main(String[] args) {
        NotificationDisplay n = new NotificationDisplay();

        check(n.take(UNKNOWN, 1000) == 0, "nessun tocco, riga ignota: telefono");
        check(n.take(2, 1000) == 2, "nessun tocco, riga sul monitor");

        n.touch(2, 1000);
        check(n.take(UNKNOWN, 1400) == 2, "tocco recente sul monitor");
        check(n.take(UNKNOWN, 1500) == 0, "il tocco vale per un avvio solo");

        n.touch(2, 1000);
        check(n.take(UNKNOWN, 1000 + TOUCH_MS) == 2, "tocco al limite");
        n.touch(2, 1000);
        check(n.take(UNKNOWN, 1001 + TOUCH_MS) == 0, "tocco scaduto, riga ignota");
        n.touch(2, 1000);
        check(n.take(3, 1001 + TOUCH_MS) == 3, "tocco scaduto: decide la riga");

        // il telefono resta com'e'
        n.touch(0, 1000);
        check(n.take(0, 1200) == 0, "tocco e riga sul telefono");
        n.touch(2, 1000);
        n.touch(0, 1500);
        check(n.take(UNKNOWN, 1600) == 0, "tocco sul telefono dopo quello sul monitor");
        n.touch(-1, 1000);
        check(n.take(UNKNOWN, 1100) == 0, "display del tocco non letto");

        // la riga puo' avere ancora il display vecchio
        n.touch(2, 1000);
        check(n.take(0, 1200) == 2, "tocco sul monitor, riga data sul telefono");

        System.out.println(checks + " checks, " + failures + " failures");
        System.exit(failures == 0 ? 0 : 1);
    }

    private static void check(boolean ok, String what) {
        checks++;
        if (!ok) { failures++; System.out.println("FAIL: " + what); }
    }
}
