package com.bydhud.app;

import org.junit.Test;

import static org.junit.Assert.*;

public class ShellWorkExportsTest {
    @org.junit.Rule public final org.junit.rules.TemporaryFolder temp = new org.junit.rules.TemporaryFolder();

    @Test public void recoveredShareRequiresAllVolumesAndKeepsTheOriginalDeadline() throws Exception {
        java.io.File first = temp.newFile(), last = temp.newFile();
        java.util.List<java.io.File> volumes = java.util.Arrays.asList(first, last);
        java.nio.file.Files.write(first.toPath(), new byte[]{1});
        assertEquals(ConfigurationExportPhase.FAILED, VehicleConfigurationExport.restoredArchivePhase(volumes, 900, 100));
        java.nio.file.Files.write(last.toPath(), new byte[]{2});
        assertEquals(ConfigurationExportPhase.READY, VehicleConfigurationExport.restoredArchivePhase(volumes, 900, 899));
        assertEquals(ConfigurationExportPhase.EXPIRED, VehicleConfigurationExport.restoredArchivePhase(volumes, 900, 900));
        java.nio.file.Files.delete(last.toPath());
        assertEquals(ConfigurationExportPhase.FAILED, VehicleConfigurationExport.restoredArchivePhase(volumes, 900, 899));
    }

    @Test public void onlyCollectionProgressCanReachTheConfigurationPhaseParser() {
        for (String phase : new String[] {"INVENTORY", "DIAGNOSTICS", "COPYING", "ARCHIVING"}) {
            assertTrue(ShellWorkExports.isConfigurationCollectionPhase(phase));
            assertNotNull(ConfigurationExportPhase.valueOf(phase));
        }
        for (String phase : new String[] {null, "", "REGISTERED", "RUNNING", "SUCCEEDED",
                "FAILED", "CANCELLED", "INTERRUPTED", "FUTURE_SHELL_STATE"}) {
            assertFalse(ShellWorkExports.isConfigurationCollectionPhase(phase));
        }
    }
}
