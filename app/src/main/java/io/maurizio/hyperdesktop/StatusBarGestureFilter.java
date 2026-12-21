/*
 * HyperDesktop Unlock
 * Copyright (c) 2026 Maurizio Laschi (the-marox)
 * SPDX-License-Identifier: MIT
 */
package io.maurizio.hyperdesktop;

/**
 * Decide quali eventi del monitor NON devono arrivare alla cornice delle finestre
 * di HyperOS (MonitorCaptionInput): un gesto che INIZIA nella barra di stato del
 * monitor appartiene alla tendina, non alle finestre. Il "gesture monitor" della
 * cornice riceve tutti gli eventi del display e la shell puo' rubare il puntatore
 * (pilferPointers) o lavorare sul thread principale mentre la tendina scende:
 * la tendina del monitor non scendeva o scattava all'inizio (dic. 2026).
 *
 * Logica pura (niente Android): un gesto e' DOWN ... UP/CANCEL; i movimenti del
 * mouse senza tasto premuto (hover) passano sempre.
 * Un display alla volta per chiave; non thread-safe (thread principale della shell).
 */
final class StatusBarGestureFilter {

    // costanti di MotionEvent (copiate per poter provare la classe sulla JVM)
    static final int ACTION_DOWN = 0, ACTION_UP = 1, ACTION_MOVE = 2, ACTION_CANCEL = 3,
            ACTION_HOVER_MOVE = 7, ACTION_HOVER_ENTER = 9, ACTION_HOVER_EXIT = 10;

    /** Display con un gesto in corso iniziato nella barra (fino a 8 display esterni). */
    private final boolean[] skipping = new boolean[16];

    /**
     * @param display  display dell'evento (0 = telefono: mai filtrato)
     * @param action   azione mascherata (getActionMasked)
     * @param y        coordinata y sul display
     * @param barPx    altezza della barra di stato del display, 0 se sconosciuta
     * @return true se l'evento va scartato (non passato alla cornice)
     */
    boolean skip(int display, int action, float y, int barPx) {
        if (display <= 0 || display >= skipping.length) return false;
        switch (action) {
            case ACTION_DOWN:
                skipping[display] = barPx > 0 && y >= 0 && y < barPx;
                return skipping[display];
            case ACTION_UP:
            case ACTION_CANCEL: {
                boolean s = skipping[display];
                skipping[display] = false;
                return s;
            }
            case ACTION_HOVER_MOVE:
            case ACTION_HOVER_ENTER:
            case ACTION_HOVER_EXIT:
                // il mouse senza tasti non ruba mai il puntatore: passa sempre. Scartarlo
                // nella barra lasciava HyperOS senza l'uscita del mouse (capsula scura
                // bloccata sulla barra, 1.15.1-test3)
                return false;
            default:
                return skipping[display];   // MOVE e puntatori extra del gesto
        }
    }

    /** Il display e' sparito o la cornice e' stata smontata. */
    void reset(int display) {
        if (display > 0 && display < skipping.length) skipping[display] = false;
    }
}
