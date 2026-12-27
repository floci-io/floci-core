package io.floci.core.lifecycle;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HookScriptsTest {

    @Test
    void unixCommandsMatchTheImage() {
        assertEquals(List.of("/bin/sh", "01.sh"), HookScripts.command("01.sh", false, "/bin/sh"));
        assertEquals(List.of("python3", "01.py"), HookScripts.command("01.py", false, "/bin/sh"));
    }

    @Test
    void windowsCommandsUseNativeInterpreters() {
        assertEquals(List.of("powershell", "-NoProfile", "-ExecutionPolicy", "Bypass", "-File", "01.ps1"),
                HookScripts.command("01.ps1", true, "/bin/sh"));
        assertEquals(List.of("cmd", "/c", "01.bat"), HookScripts.command("01.bat", true, "/bin/sh"));
        assertEquals(List.of("python", "01.py"), HookScripts.command("01.py", true, "/bin/sh"));
    }

    @Test
    void runnableDependsOnPlatformAndShell() {
        assertTrue(HookScripts.canRun("01.sh", false, "/bin/sh"));
        assertFalse(HookScripts.canRun("01.ps1", false, "/bin/sh"));
        assertFalse(HookScripts.canRun("01.sh", true, "/bin/sh"));
        assertTrue(HookScripts.canRun("01.sh", true, "bash.exe"));
        assertFalse(HookScripts.canRun("notes.txt", true, "/bin/sh"));
    }

    @Test
    void windowsMatchesExtensionsInAnyCase() {
        assertEquals(List.of("cmd", "/c", "SETUP.BAT"), HookScripts.command("SETUP.BAT", true, "/bin/sh"));
        assertTrue(HookScripts.canRun("Init.PS1", true, "/bin/sh"));
        assertFalse(HookScripts.isScript("SEED.SH", false));
        assertTrue(HookScripts.isScript("seed.sh", false));
    }

    @Test
    void windowsIsDetectedFromOsName() {
        assertTrue(HookScripts.isWindows("Windows Server 2022"));
        assertFalse(HookScripts.isWindows("Mac OS X"));
        assertFalse(HookScripts.isWindows(null));
    }
}
