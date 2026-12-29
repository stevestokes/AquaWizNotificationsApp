package app.aquawiznotifier
import org.junit.Assert.*
import org.junit.Test

class DailyDoseTest {
    private fun e(k:String,a:String,s:String="Manual dose",name:String="Mg")=TankEvent(k,"Manual+Dosing",s,name,a)
    @Test fun correctedAndPending(){
        val lines=doseLines(listOf(e("dose:a","2.100000000000001 mL actual · 40 mL excluded · 42.1 mL reported"),e("dose:b","Awaiting sync · 40 mL excluded"),e("sentia-maintenance:x","40 mL")),emptyMap())
        assertEquals(listOf("2.1 mL","Pending"),lines.map{it.amount})
    }
    @Test fun manualAndTankTotalsStaySeparate(){
        val rows=doseLines(listOf(e("a","20 mL · 14 mL display, 3 mL each frag"),e("b","1.25 mL"),e("c","3 drops"),e("d","0.9"),e("e","2 mL","Frag")),emptyMap())
        assertEquals(listOf("21.25 mL","3 drops","0.9 · unit?","2 mL"),rows.map{it.amount})
    }
    @Test fun useMeasuredDoseOnly(){
        val row=doseLines(listOf(e("x","8.4 dKH · 50 mL","AquaWiz"),e("y","8.2 dKH","AquaWiz")),mapOf("x" to 1.0,"y" to 2.5)).single()
        assertEquals("Alk",row.name);assertEquals("3.5 mL",row.amount)
    }
}
