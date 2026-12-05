/*
 * HyperDesktop Unlock
 * Copyright (c) 2026 Maurizio Laschi (the-marox)
 * SPDX-License-Identifier: MIT
 */
package io.maurizio.hyperdesktop;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
/**
 * Registro dei display esterni collegati: id del display -> chi lo possiede.
 *
 * Serve a sapere quale monitor esterno e' "attivo" (il primo collegato) e a
 * togliere la registrazione quando chi l'ha aggiunta sparisce. L'ordine di
 * inserimento e' quello che conta, quindi LinkedHashMap.
 *
 * Non e' sincronizzato: va usato solo dentro il lock di WindowManager, come
 * fanno gli hook che lo chiamano.
 */
final class ExternalDisplayTracker {
    private final LinkedHashMap<Integer, Object> owners = new LinkedHashMap<>();
    /** Registra il display; id non validi o owner nulli vengono ignorati. */
    void add(int id, Object owner) {
        if (id > 0 && owner != null) owners.put(id, owner);
    }
    /** Id del display attivo (il primo collegato), -1 se non ce n'e'. */
    int activeId() {
        Iterator<Integer> it = owners.keySet().iterator();
        return it.hasNext() ? it.next() : -1;
    }
    /** Toglie la prima registrazione fatta da owner e la restituisce. */
    void remove(Object owner) {
        Iterator<Map.Entry<Integer, Object>> it = owners.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<Integer, Object> e = it.next();
            if (e.getValue() == owner) { it.remove(); return; }
        }
    }
}
