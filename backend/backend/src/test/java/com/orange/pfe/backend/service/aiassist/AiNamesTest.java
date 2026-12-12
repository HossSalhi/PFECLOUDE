package com.orange.pfe.backend.service.aiassist;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** Anonymisation avant envoi à l'IA : aucun nom réel ne doit quitter le système, et la restauration doit être fidèle. */
class AiNamesTest {

    @Test
    void aliasesAreSequentialAndStablePerName() {
        AiNames names = new AiNames();
        assertEquals("Technicien A", names.alias("Alice"));
        assertEquals("Technicien B", names.alias("Bob"));
        assertEquals("Technicien A", names.alias("Alice"), "le même nom garde le même alias");
    }

    @Test
    void countersAreIndependentPerPrefix() {
        AiNames names = new AiNames();
        assertEquals("Machine A", names.alias("srv-1", "Machine"));
        assertEquals("Application A", names.alias("api", "Application"));
        assertEquals("Machine B", names.alias("srv-2", "Machine"));
    }

    @Test
    void blankAndNullNamesShareTheUnknownKey() {
        AiNames names = new AiNames();
        String first = names.alias(null);
        assertEquals(first, names.alias("   "));
        assertEquals(first, names.alias(""));
    }

    @Test
    void restoreReplacesAliasesWithRealNames() {
        AiNames names = new AiNames();
        names.alias("Alice");
        names.alias("Bob");
        assertEquals("Alice a traité le dossier de Bob", names.restore("Technicien A a traité le dossier de Technicien B"));
    }

    @Test
    void restoreToleratesTypographicSpacesPluralAndCase() {
        AiNames names = new AiNames();
        names.alias("Alice");
        names.alias("srv-1", "Machine");
        assertEquals("Alice", names.restore("Technicien A"), "espace insécable");
        assertEquals("Alice", names.restore("Technicien A"), "espace fine insécable");
        assertEquals("srv-1", names.restore("Machines A"), "pluriel");
        assertEquals("srv-1", names.restore("machine A"), "casse du mot");
    }

    @Test
    void restoreNeverTouchesOrdinaryWords() {
        AiNames names = new AiNames();
        names.alias("srv-1", "Machine");
        String text = "la machine a plusieurs disques";
        assertEquals(text, names.restore(text), "la lettre de l'alias doit être une majuscule isolée");
    }

    @Test
    void restoreHandlesNullAndUnknownText() {
        AiNames names = new AiNames();
        assertNull(names.restore(null));
        assertEquals("rien à remplacer", names.restore("rien à remplacer"));
    }
}
