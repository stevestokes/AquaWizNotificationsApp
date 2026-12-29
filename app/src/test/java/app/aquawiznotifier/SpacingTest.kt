package app.aquawiznotifier

import android.content.Context
import android.content.res.Configuration
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[28])
class SpacingTest {
    private val ctx:Context get()=RuntimeEnvironment.getApplication()
    private fun layout(v:View,width:Int) {
        v.measure(View.MeasureSpec.makeMeasureSpec(AwUi.dp(v.context,width),View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0,View.MeasureSpec.UNSPECIFIED))
        v.layout(0,0,v.measuredWidth,v.measuredHeight)
    }

    @Test fun rowAndStackKeepGapsAtPhoneWidths() {
        for(width in listOf(288,328,380)) {
            val root=LinearLayout(ctx).apply{orientation=LinearLayout.VERTICAL}
            val hero=SummaryHero(ctx).apply{show("AquaWiz", "Signed in","Controller","KH1-00-05117")}
            root.addView(hero)
            val row=LinearLayout(ctx)
            val prev=AwUi.button(ctx,"Previous day")
            val next=AwUi.button(ctx,"Next day")
            row.addView(prev,AwUi.equal(ctx,0));row.addView(next,AwUi.equal(ctx,1))
            root.addView(row,AwUi.stacked(ctx,AwUi.SECTION_GAP))
            val third=AwUi.button(ctx,"Disconnect")
            root.addView(third,AwUi.stacked(ctx))
            layout(root,width)
            assertEquals(AwUi.dp(ctx,AwUi.SECTION_GAP),row.top-hero.bottom)
            assertEquals(AwUi.dp(ctx,AwUi.CONTROL_GAP),next.left-prev.right)
            assertEquals(AwUi.dp(ctx,AwUi.CONTROL_GAP),third.top-row.bottom)
            assertTrue(next.right<=row.width)
        }
    }

    @Test fun heroAllowsLongValueToFitAvailableWidth() {
        for(scale in listOf(1f,1.4f,1.8f)) {
            val c=ctx.createConfigurationContext(Configuration(ctx.resources.configuration).apply{fontScale=scale})
            val hero=SummaryHero(c).apply{show("AquaWiz","Signed in","Controller","KH1-00-05117")}
            layout(hero,288)
            val right=hero.getChildAt(1) as LinearLayout
            val value=right.getChildAt(1) as TextView
            assertEquals("KH1-00-05117",value.text.toString())
            assertEquals(2,value.maxLines)
            assertTrue(value.autoSizeTextType==TextView.AUTO_SIZE_TEXT_TYPE_UNIFORM)
            assertTrue(value.width>0)
            assertTrue(value.right<=right.width-right.paddingRight)
        }
    }
}
