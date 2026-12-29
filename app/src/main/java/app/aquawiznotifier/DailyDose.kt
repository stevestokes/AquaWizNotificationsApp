package app.aquawiznotifier

import java.math.BigDecimal
import java.math.RoundingMode

internal data class DoseLine(val name:String,val amount:String,val source:String,val events:List<TankEvent>)
private data class DoseKey(val name:String,val unit:String,val source:String,val separate:String="")
private val amountPattern=Regex("""^\s*(\d+(?:\.\d+)?|\.\d+)\s*(mL|µL|μL|uL|L|mg|g|drops?|vials?|caps?|tablets?|tsp|dKH)(?=$|[\s·,;(])""",RegexOption.IGNORE_CASE)
private fun displayAmount(n:BigDecimal):String {
    val rounded=n.setScale(3,RoundingMode.HALF_UP)
    return (if(rounded.signum()==0)n else rounded).stripTrailingZeros().toPlainString()
}
internal fun doseLines(items:List<TankEvent>,aw:Map<String,Double>):List<DoseLine>{
    val groups=linkedMapOf<DoseKey,MutableList<Pair<TankEvent,BigDecimal?>>>()
    for(e in items){
        if("Dosing" !in e.type || "Alerts" in e.type || e.key.startsWith("sentia-maintenance:"))continue
        val ml=aw[e.key]?.takeIf{it.isFinite()&&it>0}
        val name=if(ml!=null)"Alk" else e.title.trim()
        val match=amountPattern.find(e.detail)
        val v=ml?.let{BigDecimal.valueOf(it)}?:match?.groupValues?.get(1)?.toBigDecimalOrNull()
        val unit=if(ml!=null)"mL" else when(val raw=match?.groupValues?.get(2)?.lowercase()){
            "ml"->"mL"
            "ul","μl","µl"->"µL"
            "l"->"L"
            "dkh"->"dKH"
            null->if(e.detail.startsWith("Awaiting sync"))"Pending" else e.detail.trim().toBigDecimalOrNull()?.let{displayAmount(it)+" · unit?"}?:"See details"
            else->raw.removeSuffix("s")
        }
        val key=DoseKey(name,unit,e.source,if(v==null||e.key.startsWith("dose:"))e.key else "")
        groups.getOrPut(key){mutableListOf()}.add(e to v)
    }
    return groups.map{(key,entries)->
        val total=entries.mapNotNull{it.second}.reduceOrNull(BigDecimal::add)
        val plural=if(key.unit in listOf("drop","vial","cap","tablet")&&total?.compareTo(BigDecimal.ONE)!=0)"s" else ""
        DoseLine(key.name,if(total==null)key.unit else displayAmount(total)+" "+key.unit+plural,key.source,entries.map{it.first})
    }.sortedBy{it.name.lowercase()}
}
