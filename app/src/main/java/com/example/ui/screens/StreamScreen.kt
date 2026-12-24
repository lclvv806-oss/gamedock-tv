package com.example.ui.screens

import android.view.KeyEvent
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.CallEnd
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.Menu
import androidx.compose.material.icons.rounded.Mouse
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.example.R
import com.example.core.model.RemoteControlAction
import com.example.core.model.StreamTelemetry
import com.example.core.scrcpy.HidDescriptors
import com.example.ui.components.TvFocusableCard
import com.example.ui.theme.PrimaryViolet
import com.example.ui.theme.StatusError
import com.example.ui.theme.StatusErrorContainer
import com.example.ui.theme.StatusReady
import kotlinx.coroutines.delay

@Composable
fun StreamScreen(
    telemetry: StreamTelemetry,
    lastActionMessage: String?,
    onAttachSurface: (android.view.Surface?) -> Unit,
    onRemoteAction: (RemoteControlAction) -> Unit,
    onHidKeyEvent: (Int, Boolean) -> Unit,
    onHidMouseMove: (Float, Float) -> Unit,
    onHidMouseButtons: (Int) -> Unit,
    onHidMouseScroll: (Float) -> Unit,
    onReleaseAllHidInputs: () -> Unit,
    onShowMessage: (String) -> Unit,
    onDisconnect: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var panelVisible by remember { mutableStateOf(true) }
    var pointerCaptured by remember { mutableStateOf(false) }
    var lastInteractionMillis by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var surfaceViewRef by remember { mutableStateOf<SurfaceView?>(null) }

    val ctrlAltHint = stringResource(R.string.stream_capture_active)

    // Exit capture safely before navigating back
    BackHandler {
        val view = surfaceViewRef
        if (pointerCaptured && view != null) {
            view.releasePointerCapture()
            pointerCaptured = false
            onReleaseAllHidInputs()
            panelVisible = true
            lastInteractionMillis = System.currentTimeMillis()
        } else if (!panelVisible) {
            panelVisible = true
            lastInteractionMillis = System.currentTimeMillis()
        } else {
            onDisconnect()
        }
    }

    LaunchedEffect(panelVisible, lastInteractionMillis, pointerCaptured) {
        if (panelVisible && !pointerCaptured) {
            delay(5000L)
            panelVisible = false
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            runCatching {
                surfaceViewRef?.releasePointerCapture()
                onReleaseAllHidInputs()
                onAttachSurface(null)
            }
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black),
    ) {
        // Real SurfaceView for H.264 MediaCodec decoding + Android Pointer Capture (API 26+)
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                object : SurfaceView(ctx) {
                    override fun onPointerCaptureChange(hasCapture: Boolean) {
                        super.onPointerCaptureChange(hasCapture)
                        pointerCaptured = hasCapture
                        if (!hasCapture) {
                            onReleaseAllHidInputs()
                            panelVisible = true
                            lastInteractionMillis = System.currentTimeMillis()
                        }
                    }
                }.apply {
                    isFocusable = true
                    isFocusableInTouchMode = true
                    keepScreenOn = true
                    surfaceViewRef = this

                    holder.addCallback(object : SurfaceHolder.Callback {
                        override fun surfaceCreated(holder: SurfaceHolder) {
                            onAttachSurface(holder.surface)
                        }

                        override fun surfaceChanged(
                            holder: SurfaceHolder,
                            format: Int,
                            width: Int,
                            height: Int,
                        ) {
                            onAttachSurface(holder.surface)
                        }

                        override fun surfaceDestroyed(holder: SurfaceHolder) {
                            onAttachSurface(null)
                        }
                    })

                    // Clicking the video surface captures pointer for UHID gaming mouse
                    setOnClickListener { view ->
                        view.requestFocus()
                        if (!view.hasPointerCapture()) {
                            runCatching {
                                view.requestPointerCapture()
                                pointerCaptured = view.hasPointerCapture()
                                panelVisible = false
                                onShowMessage(ctrlAltHint)
                            }
                        }
                    }

                    setOnCapturedPointerListener { _: View, event: MotionEvent ->
                        when (event.actionMasked) {
                            MotionEvent.ACTION_MOVE,
                            MotionEvent.ACTION_HOVER_MOVE,
                            -> {
                                onHidMouseMove(event.x, event.y)
                                true
                            }
                            MotionEvent.ACTION_BUTTON_PRESS,
                            MotionEvent.ACTION_DOWN,
                            MotionEvent.ACTION_BUTTON_RELEASE,
                            MotionEvent.ACTION_UP,
                            -> {
                                val bs = event.buttonState
                                var mask = 0
                                if ((bs and MotionEvent.BUTTON_PRIMARY) != 0) mask = mask or HidDescriptors.MOUSE_BUTTON_LEFT
                                if ((bs and MotionEvent.BUTTON_SECONDARY) != 0) mask = mask or HidDescriptors.MOUSE_BUTTON_RIGHT
                                if ((bs and MotionEvent.BUTTON_TERTIARY) != 0) mask = mask or HidDescriptors.MOUSE_BUTTON_MIDDLE
                                if ((bs and MotionEvent.BUTTON_BACK) != 0) mask = mask or HidDescriptors.MOUSE_BUTTON_X1
                                if ((bs and MotionEvent.BUTTON_FORWARD) != 0) mask = mask or HidDescriptors.MOUSE_BUTTON_X2
                                onHidMouseButtons(mask)
                                true
                            }
                            MotionEvent.ACTION_SCROLL -> {
                                val vScroll = event.getAxisValue(MotionEvent.AXIS_VSCROLL)
                                onHidMouseScroll(vScroll)
                                true
                            }
                            else -> true
                        }
                    }

                    setOnKeyListener { view, keyCode, event ->
                        // Ctrl + Alt releases pointer capture immediately on TV
                        if (event.action == KeyEvent.ACTION_DOWN && event.isCtrlPressed && event.isAltPressed) {
                            if (view.hasPointerCapture()) {
                                view.releasePointerCapture()
                            }
                            pointerCaptured = false
                            onReleaseAllHidInputs()
                            panelVisible = true
                            lastInteractionMillis = System.currentTimeMillis()
                            return@setOnKeyListener true
                        }

                        if (keyCode == KeyEvent.KEYCODE_MENU && event.action == KeyEvent.ACTION_DOWN && !view.hasPointerCapture()) {
                            panelVisible = !panelVisible
                            lastInteractionMillis = System.currentTimeMillis()
                            return@setOnKeyListener true
                        }

                        if (view.hasPointerCapture()) {
                            when (event.action) {
                                KeyEvent.ACTION_DOWN -> onHidKeyEvent(keyCode, true)
                                KeyEvent.ACTION_UP -> onHidKeyEvent(keyCode, false)
                            }
                            true
                        } else {
                            false
                        }
                    }
                }
            },
        )

        // Waiting for first decoded H.264 frame / stream error overlay
        if (telemetry.waitingForFirstFrame || telemetry.errorMessage != null) {
            Surface(
                shape = RoundedCornerShape(24.dp),
                color = Color(0xCC0D1020),
                border = BorderStroke(
                    1.dp,
                    if (telemetry.errorMessage != null) StatusError else PrimaryViolet.copy(alpha = 0.6f),
                ),
                modifier = Modifier.align(Alignment.Center),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 24.dp, vertical = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    if (telemetry.errorMessage == null) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(22.dp),
                            strokeWidth = 2.5.dp,
                            color = PrimaryViolet,
                        )
                    }
                    Text(
                        text = telemetry.errorMessage ?: stringResource(R.string.stream_waiting_video),
                        style = MaterialTheme.typography.titleMedium,
                        color = if (telemetry.errorMessage != null) StatusError else Color.White,
                    )
                }
            }
        }

        // Top telemetry pill
        Surface(
            shape = RoundedCornerShape(50),
            color = Color(0x9E0D1020),
            border = BorderStroke(1.dp, Color.White.copy(alpha = 0.14f)),
            modifier = Modifier
                .align(Alignment.TopStart)
                .padding(horizontal = 20.dp, vertical = 14.dp),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .background(
                            if (telemetry.errorMessage != null) StatusError else StatusReady,
                            CircleShape,
                        ),
                )
                val sizeLabel = if (telemetry.width > 0 && telemetry.height > 0) {
                    "${telemetry.width}×${telemetry.height}"
                } else {
                    "H.264"
                }
                Text(
                    text = "${telemetry.deviceName.ifEmpty { "Android" }} • $sizeLabel • ${telemetry.fps} FPS • ${telemetry.bitrateMbps} Мбит/с",
                    style = MaterialTheme.typography.labelMedium,
                    color = Color.White,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        // Transient action / capture hint pill
        AnimatedVisibility(
            visible = lastActionMessage != null,
            enter = fadeIn() + slideInVertically { -it / 2 },
            exit = fadeOut() + slideOutVertically { -it / 2 },
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(top = 56.dp),
        ) {
            Surface(
                shape = RoundedCornerShape(50),
                color = MaterialTheme.colorScheme.primaryContainer,
                border = BorderStroke(1.dp, PrimaryViolet),
            ) {
                Text(
                    text = lastActionMessage.orEmpty(),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                    maxLines = 1,
                    softWrap = false,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
                )
            }
        }

        // Compact reveal button when panel is hidden
        if (!panelVisible) {
            TvFocusableCard(
                onClick = {
                    panelVisible = true
                    lastInteractionMillis = System.currentTimeMillis()
                },
                shape = RoundedCornerShape(50),
                containerColor = Color(0xBD11152A),
                focusedScale = 1.05f,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 16.dp)
                    .heightIn(min = 48.dp)
                    .testTag("stream_show_panel_button"),
            ) { _ ->
                Row(
                    modifier = Modifier.padding(horizontal = 18.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.KeyboardArrowUp,
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.size(20.dp),
                    )
                    Text(
                        text = stringResource(R.string.stream_btn_show_panel),
                        style = MaterialTheme.typography.labelLarge,
                        color = Color.White,
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }
        }

        // Floating control bar: Назад, Домой, Меню, Захват/Отпустить, Отключить, Скрыть
        AnimatedVisibility(
            visible = panelVisible,
            enter = fadeIn(spring()) + slideInVertically(spring()) { it },
            exit = fadeOut(spring()) + slideOutVertically(spring()) { it },
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(horizontal = 16.dp, vertical = 18.dp),
        ) {
            Surface(
                shape = RoundedCornerShape(30.dp),
                color = Color(0xEB131628),
                border = BorderStroke(1.5.dp, MaterialTheme.colorScheme.outline),
            ) {
                Row(
                    modifier = Modifier
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    StreamControlButton(
                        icon = Icons.AutoMirrored.Rounded.ArrowBack,
                        label = stringResource(R.string.stream_btn_back),
                        onClick = {
                            lastInteractionMillis = System.currentTimeMillis()
                            onRemoteAction(RemoteControlAction.BACK)
                        },
                        modifier = Modifier.testTag("stream_back_button"),
                    )
                    StreamControlButton(
                        icon = Icons.Rounded.Home,
                        label = stringResource(R.string.stream_btn_home),
                        onClick = {
                            lastInteractionMillis = System.currentTimeMillis()
                            onRemoteAction(RemoteControlAction.HOME)
                        },
                        modifier = Modifier.testTag("stream_home_button"),
                    )
                    StreamControlButton(
                        icon = Icons.Rounded.Menu,
                        label = stringResource(R.string.stream_btn_menu),
                        onClick = {
                            lastInteractionMillis = System.currentTimeMillis()
                            onRemoteAction(RemoteControlAction.MENU)
                        },
                        modifier = Modifier.testTag("stream_menu_button"),
                    )
                    StreamControlButton(
                        icon = Icons.Rounded.Mouse,
                        label = if (pointerCaptured) {
                            stringResource(R.string.stream_btn_release)
                        } else {
                            stringResource(R.string.stream_btn_capture)
                        },
                        containerColor = if (pointerCaptured) {
                            MaterialTheme.colorScheme.primaryContainer
                        } else {
                            MaterialTheme.colorScheme.surfaceContainerHigh
                        },
                        onClick = {
                            val view = surfaceViewRef
                            if (view != null) {
                                if (view.hasPointerCapture()) {
                                    view.releasePointerCapture()
                                    pointerCaptured = false
                                    onReleaseAllHidInputs()
                                } else {
                                    view.requestFocus()
                                    runCatching {
                                        view.requestPointerCapture()
                                        pointerCaptured = view.hasPointerCapture()
                                        panelVisible = false
                                        onShowMessage(ctrlAltHint)
                                    }
                                }
                            }
                        },
                        modifier = Modifier.testTag("stream_capture_button"),
                    )
                    StreamControlButton(
                        icon = Icons.Rounded.CallEnd,
                        label = stringResource(R.string.stream_btn_disconnect),
                        containerColor = StatusErrorContainer,
                        contentColor = StatusError,
                        focusBorderColor = StatusError,
                        onClick = onDisconnect,
                        modifier = Modifier.testTag("stream_disconnect_button"),
                    )
                    StreamControlButton(
                        icon = Icons.Rounded.Close,
                        label = stringResource(R.string.stream_btn_hide_panel),
                        onClick = { panelVisible = false },
                        modifier = Modifier.testTag("stream_hide_panel_button"),
                    )
                }
            }
        }
    }
}

@Composable
private fun StreamControlButton(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainerHigh,
    contentColor: Color = MaterialTheme.colorScheme.onSurface,
    focusBorderColor: Color = PrimaryViolet,
) {
    TvFocusableCard(
        onClick = onClick,
        shape = RoundedCornerShape(20.dp),
        containerColor = containerColor,
        focusBorderColor = focusBorderColor,
        focusedScale = 1.05f,
        modifier = modifier.heightIn(min = 48.dp),
    ) { _ ->
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = label,
                tint = contentColor,
                modifier = Modifier.size(18.dp),
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                color = contentColor,
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}
