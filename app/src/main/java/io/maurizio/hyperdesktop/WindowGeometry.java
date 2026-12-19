/*
 * HyperDesktop Unlock
 * Copyright (c) 2026 Maurizio Laschi (the-marox)
 * SPDX-License-Identifier: MIT
 */
package io.maurizio.hyperdesktop;

/**
 * Calcoli delle finestre libere sul monitor, senza API Android (testati in tests/).
 * Un rettangolo e' un int[4] {left, top, right, bottom} in pixel del display.
 *
 * HyperOS disegna le finestre libere SCALATE (le prove di dicembre 2026 sullo
 * Xiaomi 15 mostrano mFreeformScale = 0.7): la finestra visibile parte dall'angolo
 * in alto a sinistra dei limiti logici del task ed e' larga/alta scale volte tanto.
 * Per mettere la finestra VISIBILE in un punto preciso (meta' schermo, centro) i
 * limiti logici vanno quindi calcolati dividendo per la scala. Con scala 1 i due
 * rettangoli coincidono.
 */
final class WindowGeometry {

    /** Parte del monitor occupata da una finestra nuova (visibile): 60% x 75%. */
    static final float DEFAULT_W = 0.60f, DEFAULT_H = 0.75f;
    /** Lato minimo di una finestra visibile, in pixel. */
    static final int MIN_SIDE = 200;

    /** Limiti logici che fanno comparire la finestra visibile in {@code visible}. */
    static int[] logicalFor(int[] visible, float scale) {
        float s = sane(scale);
        int w = Math.round((visible[2] - visible[0]) / s);
        int h = Math.round((visible[3] - visible[1]) / s);
        return new int[] { visible[0], visible[1], visible[0] + w, visible[1] + h };
    }

    /** Finestra visibile per dei limiti logici. */
    static int[] visibleOf(int[] logical, float scale) {
        float s = sane(scale);
        int w = Math.round((logical[2] - logical[0]) * s);
        int h = Math.round((logical[3] - logical[1]) * s);
        return new int[] { logical[0], logical[1], logical[0] + w, logical[1] + h };
    }

    /**
     * Finestra visibile per un'app aperta in finestra: DEFAULT_W x DEFAULT_H del
     * monitor (sotto l'eventuale barra in alto, alta {@code top}), centrata.
     */
    static int[] defaultVisible(int dw, int dh, int top) {
        int areaH = Math.max(MIN_SIDE, dh - top);
        int w = Math.max(MIN_SIDE, Math.round(dw * DEFAULT_W));
        int h = Math.max(MIN_SIDE, Math.round(areaH * DEFAULT_H));
        return centered(w, h, dw, dh, top);
    }

    /** Rettangolo w x h centrato nell'area utile (sotto {@code top}). */
    static int[] centered(int w, int h, int dw, int dh, int top) {
        w = Math.min(w, dw);
        h = Math.min(h, Math.max(1, dh - top));
        int l = (dw - w) / 2;
        int t = top + (dh - top - h) / 2;
        return new int[] { l, t, l + w, t + h };
    }

    /** Meta' sinistra o destra dell'area utile. */
    static int[] half(boolean left, int dw, int dh, int top) {
        int mid = dw / 2;
        return left ? new int[] { 0, top, mid, dh } : new int[] { mid, top, dw, dh };
    }

    /** Tutta l'area utile (finestra "ingrandita", con la cornice ancora visibile). */
    static int[] full(int dw, int dh, int top) {
        return new int[] { 0, top, dw, dh };
    }

    /** Stessi rettangoli a meno di {@code tol} pixel per lato. */
    static boolean near(int[] a, int[] b, int tol) {
        if (a == null || b == null || a.length != 4 || b.length != 4) return false;
        for (int i = 0; i < 4; i++) if (Math.abs(a[i] - b[i]) > tol) return false;
        return true;
    }

    /** La stessa finestra visibile, spostata al centro dell'area utile. */
    static int[] centerVisible(int[] visible, int dw, int dh, int top) {
        return centered(visible[2] - visible[0], visible[3] - visible[1], dw, dh, top);
    }

    static boolean isEmpty(int[] r) {
        return r == null || r.length != 4 || r[2] <= r[0] || r[3] <= r[1];
    }

    /** Scala plausibile (0.3..1); fuori intervallo vale 1. */
    static float sane(float scale) {
        return (scale >= 0.3f && scale <= 1f) ? scale : 1f;
    }

    private WindowGeometry() {}
}
