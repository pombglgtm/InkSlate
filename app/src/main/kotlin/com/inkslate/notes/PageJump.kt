package com.inkslate.notes

import android.view.KeyEvent
import android.view.MotionEvent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.motionEventSpy
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

internal fun pageError(input: String,total: Int): String? = when {
    input.isEmpty() -> "请输入页码"
    input.any { it !in '0'..'9' } -> "页码只能包含数字"
    input.toIntOrNull() !in 1..total -> "请输入 1 到 $total 之间的页码"
    else -> null
}

@Composable internal fun PagePosition(model: NotebookModel,finishInput: () -> Unit) {
    val session = model.rich ?: return
    val total = model.pages.size
    if (model.infinite || total == 0) return
    val current = model.index+1
    Box(Modifier.defaultMinSize(minWidth=48.dp,minHeight=48.dp).clickable(
        enabled=!model.busy,role=Role.Button,onClickLabel="跳转到指定页") {
        finishInput()
        session.pagePicker=true
    }.padding(horizontal=4.dp),contentAlignment=Alignment.Center) {
        Text("$current / $total",style=MaterialTheme.typography.labelLarge,maxLines=1)
    }
    if (!session.pagePicker) return
    DisposableEffect(session) { onDispose { session.pagePicker=false } }
    PageJumpDialog(current,total,{ session.pagePicker=false }) { number ->
        if (model.rich === session && session.pagePicker && number in 1..model.pages.size) {
            session.pagePicker=false
            finishInput()
            model.jump(number-1)
        }
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable private fun PageJumpDialog(current: Int,total: Int,dismiss: () -> Unit,jump: (Int)->Unit) {
    var input by rememberSaveable(current,total) { mutableStateOf("") }
    var validate by rememberSaveable(current,total) { mutableStateOf(false) }
    var target by remember(current,total) { mutableStateOf<Int?>(null) }
    val error = if (validate && target == null) pageError(input,total) else null
    fun submit() {
        validate = true
        if (pageError(input,total) == null) jump(input.toInt())
    }
    AlertDialog(onDismissRequest=dismiss,title={ Text("跳转页码") },
        text={
            Column(Modifier.verticalScroll(rememberScrollState())) {
                OutlinedTextField(target?.toString() ?: input,{
                    target=null
                    input=it
                    validate=true
                },Modifier.fillMaxWidth().onPreviewKeyEvent {
                    val event=it.nativeKeyEvent
                    if (event.keyCode != KeyEvent.KEYCODE_ENTER && event.keyCode != KeyEvent.KEYCODE_NUMPAD_ENTER) false
                    else {
                        if (event.action==KeyEvent.ACTION_DOWN && event.repeatCount==0) submit()
                        true
                    }
                },singleLine=true,isError=error!=null,label={ Text("目标页码") },
                    placeholder={ Text("1 – $total") },
                    keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Number,imeAction=ImeAction.Done),
                    keyboardActions=KeyboardActions(onDone={ submit() }))
                if (error != null) Text(error,color=MaterialTheme.colorScheme.error,style=MaterialTheme.typography.bodySmall)
                val preview = target ?: if (pageError(input,total)==null) input.toInt() else current
                Text("第 $preview / $total 页",Modifier.padding(top=14.dp),style=MaterialTheme.typography.titleMedium)
                if (total > 1) {
                    val slider = rememberSliderState(value=current.toFloat(),trackRange=1f..total.toFloat())
                    // A cancelled drag can also deliver a finished callback. Observe the
                    // pointer stream before Material handles it; keyboard and accessibility
                    // actions require no pointer. No discrete tick array for large PDFs.
                    var released by remember { mutableStateOf(true) }
                    SideEffect { if (target == null) slider.value=preview.toFloat() }
                    Slider(slider,{ value ->
                        slider.value=value
                        target=value.roundToInt().coerceIn(1,total)
                    },Modifier.fillMaxWidth().semantics {
                        contentDescription="快速定位页码"
                        // A cancelled press before touch slop may never deliver "finished".
                        // Accessibility changes are complete operations, independent of touch.
                        setProgress { value ->
                            if (!value.isFinite()) return@setProgress false
                            val number = value.roundToInt().coerceIn(1,total)
                            if (number == preview) return@setProgress false
                            jump(number)
                            true
                        }
                    }.onPreviewKeyEvent { released=true; false }.motionEventSpy { e ->
                        when (e.actionMasked) {
                            MotionEvent.ACTION_DOWN,MotionEvent.ACTION_CANCEL -> released=false
                            MotionEvent.ACTION_UP -> released=e.flags and MotionEvent.FLAG_CANCELED == 0
                        }
                    },onValueChangeFinished={
                        // A cancelled preview leaves the user's typed number intact.
                        val result=target
                        target=null
                        if (released && result!=null) jump(result)
                        released=true
                    })
                }
            }
        },
        dismissButton={ TextButton(onClick=dismiss) { Text("取消") } },
        confirmButton={ TextButton(onClick=::submit) { Text("跳转") } })
}
