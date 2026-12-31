package com.inkslate.notes

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.inkslate.canvas.MarginRatios
import com.inkslate.canvas.PageMargins
import com.inkslate.canvas.PageTemplate
import com.inkslate.storage.PageEntity
import kotlin.math.roundToInt

private val edges = listOf("右","下","左","上")

@Composable internal fun MarginDialog(model: NotebookModel,page: PageEntity,
                                     dismiss: () -> Unit,applied: () -> Unit) {
    var side by rememberSaveable(page.id) { mutableIntStateOf(0) }
    var values by rememberSaveable(page.id) { mutableStateOf(floatArrayOf(
        page.marginRight/page.width,page.marginBottom/page.height,
        page.marginLeft/page.width,page.marginTop/page.height)) }
    var pattern by rememberSaveable(page.id) { mutableStateOf(page.margins.pattern) }
    var all by rememberSaveable(page.id) { mutableStateOf(false) }
    fun update(ratio: Float) {
        values = values.copyOf().also { it[side] = ratio }
    }
    val ratios = MarginRatios(values[2],values[0],values[3],values[1],pattern)
    val valid = runCatching { ratios.on(page.width,page.height,page.margins) }.isSuccess
    val ordinal = model.pages.indexOf(page)
    val allowed = valid && !model.busy && !model.infinite && ordinal >= 0
    Dialog(dismiss,properties=DialogProperties(usePlatformDefaultWidth=false)) {
        Surface(Modifier.safeDrawingPadding().padding(12.dp).widthIn(max=456.dp).fillMaxWidth(),
            shape=MaterialTheme.shapes.extraLarge,tonalElevation=6.dp) {
            Column(Modifier.padding(horizontal=18.dp,vertical=10.dp)) {
                Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                    Text("页面留白",Modifier.weight(1f),style=MaterialTheme.typography.titleLarge)
                    TextButton({
                        values = FloatArray(4)
                        pattern = PageTemplate.BLANK
                    }) { Text("重置留白") }
                }
                Column(Modifier.weight(1f,fill=false).verticalScroll(rememberScrollState())) {
                    MarginPreview(page,ratios)
                    Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(4.dp)) {
                        edges.forEachIndexed { i,label ->
                            val percent = (values[i]*100).roundToInt()
                            Surface({ side=i },Modifier.weight(1f).padding(vertical=8.dp),
                                color=if (i==side) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainerHighest,
                                shape=MaterialTheme.shapes.medium) {
                                Column(Modifier.padding(vertical=7.dp),horizontalAlignment=Alignment.CenterHorizontally) {
                                    Text(label,style=MaterialTheme.typography.labelMedium)
                                    Text("$percent%",style=MaterialTheme.typography.titleSmall)
                                }
                            }
                        }
                    }
                    Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                        for (percent in listOf(0,30,50,100)) {
                            val label = if (percent==0) "0%" else "+$percent%"
                            FilterChip(values[side]==percent/100f,{ update(percent/100f) },{ Text(label) })
                        }
                    }
                    val slider = rememberSliderState(value=values[side]*100,trackRange=0f..150f)
                    SideEffect { slider.value = values[side]*100 }
                    Slider(slider,{
                        slider.value = it.roundToInt().toFloat()
                        update(slider.value/100f)
                    },modifier=Modifier.fillMaxWidth().semantics { contentDescription = "${edges[side]}侧留白百分比" })
                    Text("留白底纹",style=MaterialTheme.typography.labelLarge)
                    Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                        for (item in PageMargins.patterns) {
                            FilterChip(pattern==item,{ pattern=item },{ Text(templateLabels[item.ordinal]) })
                        }
                    }
                    Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                        FilterChip(!all,{ all=false },{ Text("仅当前页") })
                        FilterChip(all,{ all=true },{ Text("应用到全本所有页") })
                    }
                    Text(when {
                        ordinal < 0 -> "目标页已变化，请重新选择"
                        !valid -> "超过页面尺寸限制，请减小留白"
                        all -> "按每页原始尺寸分别扩展。若缩小时会裁掉内容，整本均保持原样。"
                        else -> "第 ${ordinal+1} 页 · 按原始尺寸设置。更改后将清空本页撤销记录。"
                    },style=MaterialTheme.typography.bodySmall,color=if (!valid || ordinal<0)
                        MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Row(Modifier.fillMaxWidth().padding(top=8.dp),horizontalArrangement=Arrangement.End) {
                    TextButton(dismiss) { Text("取消") }
                    Spacer(Modifier.width(8.dp))
                    Button({
                        model.margins(page,all,ratios)
                        applied()
                    },enabled=allowed) { Text(if (all) "应用到全本" else "应用留白") }
                }
            }
        }
    }
}

@Composable private fun MarginPreview(page: PageEntity,ratios: MarginRatios) {
    val colors = MaterialTheme.colorScheme
    Canvas(Modifier.fillMaxWidth().height(124.dp).background(colors.surfaceContainerHighest,RoundedCornerShape(12.dp))
        .padding(10.dp).semantics { contentDescription="原页与留白示意图" }) {
        val w = page.width*(1+ratios.left+ratios.right)
        val h = page.height*(1+ratios.top+ratios.bottom)
        val k = minOf(size.width/w,size.height/h)
        val start = Offset((size.width-w*k)/2,(size.height-h*k)/2)
        val total = Size(w*k,h*k)
        drawRect(colors.secondaryContainer,start,total)
        val step = 7.dp.toPx()
        val ink = colors.onSecondaryContainer.copy(alpha=.38f)
        if (ratios.pattern!=PageTemplate.BLANK) {
            var y = step
            while (y<total.height) {
                if (ratios.pattern!=PageTemplate.DOTTED)
                    drawLine(ink,start+Offset(0f,y),start+Offset(total.width,y))
                else {
                    var x = step
                    while (x<total.width) {
                        drawCircle(ink,.85.dp.toPx(),start+Offset(x,y))
                        x+=step
                    }
                }
                y+=step
            }
            if (ratios.pattern==PageTemplate.GRID) {
                var x = step
                while (x<total.width) {
                    drawLine(ink,start+Offset(x,0f),start+Offset(x,total.height))
                    x+=step
                }
            }
        }
        val pos = start + Offset(page.width*k*ratios.left,page.height*k*ratios.top)
        val base = Size(page.width*k,page.height*k)
        drawRect(colors.surface,pos,base)
        drawRect(colors.primary,pos,base,style=Stroke(1.dp.toPx()))
        for (i in 1..5) {
            val y = base.height*i/7
            drawLine(colors.outlineVariant,pos+Offset(base.width*.15f,y),
                pos+Offset(base.width*(if (i==5) .6f else .85f),y),1.dp.toPx())
        }
    }
}
