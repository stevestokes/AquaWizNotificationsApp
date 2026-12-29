package app.aquawiznotifier

import org.junit.Assert.*
import org.junit.Test

class ReefAlertTest {
    @Test fun severity(){
        assertTrue(criticalReefAlert("reactor_high_plateau",""))
        assertTrue(criticalReefAlert("telemetry",""))
        assertTrue(criticalReefAlert("power_deviation.3","ReturnW · ON"))
        assertTrue(criticalReefAlert("power_deviation.6","CA-CO2W · ON"))
        assertFalse(criticalReefAlert("power_deviation.2","ATS-LightW · ON"))
        assertFalse(criticalReefAlert("reactor_sensor",""))
    }
}
