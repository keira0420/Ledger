package com.ledger.ai;

import org.junit.jupiter.api.Test;
import com.ledger.utils.PasswordHasher;
import static org.junit.jupiter.api.Assertions.*;

class PasswordHasherTest {
    @Test void saltedPasswordAndWrongPassword() {
        String first=PasswordHasher.encode("Ledger2026!");
        assertNotEquals(first,PasswordHasher.encode("Ledger2026!"));
        assertTrue(PasswordHasher.matches("Ledger2026!",first));
        assertFalse(PasswordHasher.matches("wrong-password",first));
    }
    @Test void rejectsShortOrOverlongPassword() {
        assertThrows(RuntimeException.class,()->PasswordHasher.encode("123"));
        assertThrows(RuntimeException.class,()->PasswordHasher.encode("中".repeat(25)));
    }
}
