/*
 * HyperDesktop Unlock
 * Copyright (c) 2026 Maurizio Laschi (the-marox)
 * SPDX-License-Identifier: MIT
 */
package io.maurizio.hyperdesktop;

/**
 * Su quale display va aperta l'app di una notifica toccata nella tendina (vedi
 * NotificationLaunch). Ricorda l'ultimo tocco sulla finestra della tendina: l'avvio
 * dell'app parte poco dopo, da un altro thread e a tendina gia' in chiusura.
 *
 * Logica pura (niente Android). Risposta 0 = telefono, cioe' non toccare niente.
 */
final class NotificationDisplay {

    /** Display della riga della notifica non noto. */
    static final int UNKNOWN = -1;
    /** Dopo quanto un tocco sulla tendina non vale piu' per un avvio. */
    static final long TOUCH_MS = 3000;

    private int touchDisplay;
    private long touchAt;
    private boolean touched;

    /** Dito o tasto giu'/su sulla finestra della tendina che sta su quel display. */
    synchronized void touch(int display, long now) {
        touchDisplay = Math.max(0, display);
        touchAt = now;
        touched = true;
    }

    /**
     * Un'app sta per partire da SystemUI.
     *
     * Vince il tocco recente (dice dove sta davvero l'utente); senza, il display della
     * riga della notifica, che vale anche se l'avvio arriva tardi (telefono da sbloccare).
     * Il tocco vale per un avvio solo.
     *
     * @param rowDisplay display della riga della notifica, UNKNOWN se non si sa
     * @return display esterno su cui aprire, 0 = lasciare com'e'
     */
    synchronized int take(int rowDisplay, long now) {
        boolean recent = touched && now >= touchAt && now - touchAt <= TOUCH_MS;
        touched = false;
        if (recent) return touchDisplay;
        return Math.max(0, rowDisplay);
    }
}
