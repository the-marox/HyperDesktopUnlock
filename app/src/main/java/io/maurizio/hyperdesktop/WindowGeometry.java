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

    /**
     * Limiti chiesti dal dock per il monitor ma calcolati con le misure del telefono
     * (SmartDock dopo aver ricollegato il cavo, 30 dic 2026: 240,369-960,2161 = il suo
     * formato standard, un quinto di margine, su 1200x2670 invece di 3840x2160).
     * Restituisce gli stessi limiti in proporzione sul monitor mw x mh, o null se non
     * sono del telefono. pw x ph e' il telefono; vale anche ruotato.
     */
    static int[] fromPhone(int[] r, int pw, int ph, int mw, int mh) {
        if (isEmpty(r) || pw <= 0 || ph <= 0 || mw <= 0 || mh <= 0) return null;
        if (madeFor(r, mw, mh)) return null;
        int w, h;
        if (madeFor(r, pw, ph)) { w = pw; h = ph; }
        else if (madeFor(r, ph, pw)) { w = ph; h = pw; }
        else return null;
        return new int[] { scaled(r[0], w, mw), scaled(r[1], h, mh), scaled(r[2], w, mw), scaled(r[3], h, mh) };
    }

    /** Limiti centrati, a tutta larghezza o a meta' di uno schermo w x h? (2 px di arrotondamento) */
    private static boolean madeFor(int[] r, int w, int h) {
        if (r[0] < 0 || r[1] < 0 || r[2] > w + 2 || r[3] > h + 2) return false;
        return Math.abs(r[0] + r[2] - w) <= 2                          // centrati o a tutta larghezza
                || r[0] <= 2 && Math.abs(r[2] - w / 2) <= 2            // meta' sinistra
                || Math.abs(r[0] - w / 2) <= 2 && Math.abs(r[2] - w) <= 2;   // meta' destra
    }

    private static int scaled(int v, int from, int to) {
        return Math.min(to, Math.round(v * (float) to / from));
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

    /** Quarto dell'area utile: sinistra/destra, sopra/sotto. */
    static int[] quarter(boolean left, boolean upper, int dw, int dh, int top) {
        int midX = dw / 2, midY = top + (dh - top) / 2;
        int l = left ? 0 : midX, r = left ? midX : dw;
        int t = upper ? top : midY, b = upper ? midY : dh;
        return new int[] { l, t, r, b };
    }

    /** Bordi trascinati in un ridimensionamento (bit come il ctrl di HyperOS). */
    static final int EDGE_LEFT = 1, EDGE_RIGHT = 2, EDGE_TOP = 4, EDGE_BOTTOM = 8;

    /**
     * Ridimensionamento libero: {@code down} e' la finestra visibile all'inizio, i bordi
     * in {@code edges} seguono lo spostamento (dx, dy) del puntatore. Lato minimo
     * {@code min}, dentro il display (larghezza dw) e tra {@code top} e {@code dh}.
     */
    static int[] resized(int[] down, int edges, int dx, int dy, int dw, int dh, int top, int min) {
        int l = down[0], t = down[1], r = down[2], b = down[3];
        if ((edges & EDGE_LEFT) != 0)   l = clamp(down[0] + dx, 0, r - min);
        if ((edges & EDGE_RIGHT) != 0)  r = clamp(down[2] + dx, l + min, dw);
        if ((edges & EDGE_TOP) != 0)    t = clamp(down[1] + dy, top, b - min);
        if ((edges & EDGE_BOTTOM) != 0) b = clamp(down[3] + dy, t + min, dh);
        return new int[] { l, t, r, b };
    }

    /**
     * Bordi di una finestra sotto il puntatore, per ridimensionare anche dai lati:
     * {@code out} pixel fuori dalla finestra, {@code in} dentro. 0 = nessuno. Il bordo
     * in alto e' escluso: li' c'e' la barra di HyperOS per spostare la finestra. Al
     * centro del bordo in basso (entro {@code gap} dal centro) c'e' la maniglia di HyperOS.
     */
    static int edgesAt(int[] w, float x, float y, int out, int in, int gap) {
        if (isEmpty(w)) return 0;
        if (x < w[0] - out || x > w[2] + out || y < w[1] || y > w[3] + out) return 0;
        int e = 0;
        if (x <= w[0] + in) e |= EDGE_LEFT;
        else if (x >= w[2] - in) e |= EDGE_RIGHT;
        if (y >= w[3] - in && (e != 0 || Math.abs(x - (w[0] + w[2]) / 2f) > gap)) e |= EDGE_BOTTOM;
        return e;
    }

    /** Zone di aggancio trascinando una finestra: niente, meta', quarti. */
    static final int SNAP_NONE = 0, SNAP_LEFT = 1, SNAP_RIGHT = 2,
            SNAP_TOP_LEFT = 3, SNAP_TOP_RIGHT = 4, SNAP_BOTTOM_LEFT = 5, SNAP_BOTTOM_RIGHT = 6;

    /**
     * Dove si aggancia una finestra lasciata col puntatore in (x, y): ai lati sinistro e
     * destro (entro {@code edge} pixel) la meta'; vicino agli angoli (entro un sesto
     * dell'altezza utile da sopra o da sotto) il quarto. Sopra {@code top} non si
     * aggancia: e' la zona del tutto schermo di HyperOS.
     */
    static int snapZone(float x, float y, int dw, int dh, int top, int edge) {
        if (y < top) return SNAP_NONE;
        boolean left = x <= edge, right = x >= dw - 1 - edge;
        if (!left && !right) return SNAP_NONE;
        int corner = Math.max(edge, (dh - top) / 6);
        if (y <= top + corner) return left ? SNAP_TOP_LEFT : SNAP_TOP_RIGHT;
        if (y >= dh - corner) return left ? SNAP_BOTTOM_LEFT : SNAP_BOTTOM_RIGHT;
        return left ? SNAP_LEFT : SNAP_RIGHT;
    }

    /** Finestra visibile per una zona di aggancio; null per SNAP_NONE. */
    static int[] snapRect(int zone, int dw, int dh, int top) {
        switch (zone) {
            case SNAP_LEFT: return half(true, dw, dh, top);
            case SNAP_RIGHT: return half(false, dw, dh, top);
            case SNAP_TOP_LEFT: return quarter(true, true, dw, dh, top);
            case SNAP_TOP_RIGHT: return quarter(false, true, dw, dh, top);
            case SNAP_BOTTOM_LEFT: return quarter(true, false, dw, dh, top);
            case SNAP_BOTTOM_RIGHT: return quarter(false, false, dw, dh, top);
            default: return null;
        }
    }

    private static int clamp(int v, int lo, int hi) {
        return hi < lo ? lo : Math.max(lo, Math.min(hi, v));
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
