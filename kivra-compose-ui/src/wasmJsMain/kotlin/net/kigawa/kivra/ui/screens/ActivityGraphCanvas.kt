package net.kigawa.kivra.ui.screens

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import net.kigawa.kivra.ui.SelectableText
import net.kigawa.kivra.ui.api.ApiHierarchyActivity
import net.kigawa.kivra.ui.layoutActivityGraph

/*
 * Activity Graph (docs/design/19 §4.2) の Canvas 描画。React Flow / ELK.js は使わない。
 * 列 = 深さ、行 = 順序 ([layoutActivityGraph])。箱を選ぶと詳細へ行く。
 * 実行中モード (dimInactive) では ACTIVE 以外を薄くする。
 */

private val NODE_WIDTH: Dp = 200.dp
private val NODE_HEIGHT: Dp = 64.dp
private val GAP_X: Dp = 56.dp
private val GAP_Y: Dp = 24.dp
private val PAD: Dp = 16.dp

private fun activityBorder(type: String): Color = when (type) {
    "USER" -> Color(0xFF2563EB)
    "AI" -> Color(0xFF818CF8)
    "SYSTEM" -> Color(0xFFD97706)
    else -> Color(0xFF9E9E9E)
}

private fun activityFill(status: String): Color = when (status) {
    "ACTIVE" -> Color(0xFFE8F5E9)
    "SUSPENDED" -> Color(0xFFFFF8E1)
    "ARCHIVED" -> Color(0xFFEEEEEE)
    else -> Color(0xFFF5F5F5)
}

private fun activityInk(status: String): Color = when (status) {
    "ACTIVE" -> Color(0xFF2E7D33)
    "SUSPENDED" -> Color(0xFFE65100)
    "ARCHIVED" -> Color(0xFF616161)
    else -> Color(0xFF424242)
}

/** 箱の当たり判定 (px)。描画と点の両方で同じ式を使う。 */
private data class NodeBox(val id: String, val left: Float, val top: Float, val right: Float, val bottom: Float) {
    fun contains(offset: Offset): Boolean =
        offset.x in left..right && offset.y in top..bottom
}

@Composable
internal fun ActivityGraphCanvas(
    activities: List<ApiHierarchyActivity>,
    dimInactive: Boolean,
    highlightEdges: List<net.kigawa.kivra.ui.GraphEdge> = emptyList(),
    onOpenActivity: (String) -> Unit,
) {
    val layout = remember(activities) { layoutActivityGraph(activities) }
    val byId = remember(activities) { activities.associateBy { it.id } }
    val density = LocalDensity.current
    val measurer = rememberTextMeasurer()

    val boxes = remember(layout, density) {
        with(density) {
            val nodeW = NODE_WIDTH.toPx()
            val nodeH = NODE_HEIGHT.toPx()
            val stepX = nodeW + GAP_X.toPx()
            val stepY = nodeH + GAP_Y.toPx()
            val pad = PAD.toPx()
            layout.positions.map { (id, point) ->
                val left = pad + point.col * stepX
                val top = pad + point.row * stepY
                NodeBox(id, left, top, left + nodeW, top + nodeH)
            }
        }
    }
    val canvasWidth = remember(layout, density) {
        with(density) {
            if (layout.columns == 0) PAD * 2
            else PAD * 2 + NODE_WIDTH * layout.columns + GAP_X * (layout.columns - 1)
        }
    }
    val canvasHeight = remember(layout, density) {
        with(density) {
            if (layout.rows == 0) PAD * 2
            else PAD * 2 + NODE_HEIGHT * layout.rows + GAP_Y * (layout.rows - 1)
        }
    }

    Column {
        GraphLegend()
        Spacer(Modifier.height(8.dp))
        Box(
            modifier = Modifier.fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .horizontalScroll(rememberScrollState()),
        ) {
            Canvas(
                modifier = Modifier.size(canvasWidth, canvasHeight).pointerInput(boxes) {
                    detectTapGestures { offset ->
                        boxes.firstOrNull { it.contains(offset) }?.let { onOpenActivity(it.id) }
                    }
                },
            ) {
                val nodeW = NODE_WIDTH.toPx()
                val nodeH = NODE_HEIGHT.toPx()
                val boxById = boxes.associateBy { it.id }
                val nameStyle = TextStyle(
                    fontSize = 14.sp,
                    color = Color(0xFF212121),
                )
                val subStyle = TextStyle(
                    fontSize = 11.sp,
                    color = Color(0xFF616161),
                )
                val textPad = 8.dp.toPx()
                val textWidth = (nodeW - textPad * 2).toInt().coerceAtLeast(1)
                // 辺 (親の右中央から子の左中央へ、直角に曲げる)。
                for (edge in layout.edges) {
                    val from = boxById[edge.fromId] ?: continue
                    val to = boxById[edge.toId] ?: continue
                    val x1 = from.right
                    val y1 = (from.top + from.bottom) / 2
                    val x2 = to.left
                    val y2 = (to.top + to.bottom) / 2
                    val midX = (x1 + x2) / 2
                    drawLine(Color(0xFF9E9E9E), Offset(x1, y1), Offset(midX, y1), strokeWidth = 2f)
                    drawLine(Color(0xFF9E9E9E), Offset(midX, y1), Offset(midX, y2), strokeWidth = 2f)
                    drawLine(Color(0xFF9E9E9E), Offset(midX, y2), Offset(x2, y2), strokeWidth = 2f)
                }
                // 強調辺 (通信経路など。親子線より太く前に出す)。
                for (edge in highlightEdges) {
                    val from = boxById[edge.fromId] ?: continue
                    val to = boxById[edge.toId] ?: continue
                    val x1 = from.right
                    val y1 = (from.top + from.bottom) / 2
                    val x2 = to.left
                    val y2 = (to.top + to.bottom) / 2
                    val midX = (x1 + x2) / 2
                    val color = Color(0xFF7C4DFF)
                    drawLine(color, Offset(x1, y1), Offset(midX, y1), strokeWidth = 6f)
                    drawLine(color, Offset(midX, y1), Offset(midX, y2), strokeWidth = 6f)
                    drawLine(color, Offset(midX, y2), Offset(x2, y2), strokeWidth = 6f)
                }
                // 箱。
                for (box in boxes) {
                    val activity = byId[box.id] ?: continue
                    val alpha = if (dimInactive && activity.status != "ACTIVE") 0.35f else 1f
                    drawRoundRect(
                        color = activityFill(activity.status),
                        topLeft = Offset(box.left, box.top),
                        size = Size(box.right - box.left, box.bottom - box.top),
                        cornerRadius = CornerRadius(8.dp.toPx()),
                        alpha = alpha,
                    )
                    drawRoundRect(
                        color = activityBorder(activity.type),
                        topLeft = Offset(box.left, box.top),
                        size = Size(box.right - box.left, box.bottom - box.top),
                        cornerRadius = CornerRadius(8.dp.toPx()),
                        style = Stroke(width = 3f),
                        alpha = alpha,
                    )
                    drawText(
                        measurer,
                        activity.name.ifBlank { activity.id },
                        topLeft = Offset(box.left + textPad, box.top + textPad),
                        style = nameStyle,
                        overflow = TextOverflow.Ellipsis,
                        softWrap = false,
                        maxLines = 1,
                        size = Size(textWidth.toFloat(), 20.dp.toPx()),
                    )
                    drawText(
                        measurer,
                        "${activity.type} / ${activity.status}",
                        topLeft = Offset(box.left + textPad, box.top + textPad + 20.dp.toPx()),
                        style = if (dimInactive && activity.status != "ACTIVE") {
                            subStyle.copy(color = subStyle.color.copy(alpha = 0.35f))
                        } else {
                            subStyle
                        },
                        overflow = TextOverflow.Ellipsis,
                        softWrap = false,
                        maxLines = 1,
                        size = Size(textWidth.toFloat(), 20.dp.toPx()),
                    )
                }
            }
        }
    }
}

@Composable
private fun GraphLegend() {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        SelectableText(
            "箱を選ぶと詳細へ行く。枠の色は種別 (青=User、藍=AI、橙=System)、地の色は状態。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            LegendDot(Color(0xFF2563EB), "User")
            LegendDot(Color(0xFF818CF8), "AI")
            LegendDot(Color(0xFFD97706), "System")
        }
    }
}

@Composable
private fun LegendDot(color: Color, label: String) {
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Box(modifier = Modifier.size(12.dp).padding(top = 2.dp)) {
            Canvas(modifier = Modifier.size(10.dp)) {
                drawCircle(color)
            }
        }
        SelectableText(label, style = MaterialTheme.typography.bodySmall)
        Spacer(Modifier.width(4.dp))
    }
}
