package home.kiosk

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** A notify.mobile_app_<tablet> message on screen for [seconds] (0 = until tapped). [at] keeps repeats distinct. */
data class Notice(val title: String, val message: String, val seconds: Int, val at: Long)

/** The message as a banner at the top of the screen; a tap closes it. */
@Composable
fun NoticeBanner(n: Notice, modifier: Modifier, onClose: () -> Unit) {
    Box(modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.TopCenter) {
        Row(
            Modifier.widthIn(max = 640.dp).fillMaxWidth().shadow(12.dp, RoundedCornerShape(24.dp)).clip(RoundedCornerShape(24.dp))
                .background(Chip).clickable(onClick = onClose).padding(horizontal = 20.dp, vertical = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.size(40.dp).clip(CircleShape).background(Amber), contentAlignment = Alignment.Center) {
                Icon(Icons.Rounded.Notifications, null, tint = CardBg, modifier = Modifier.size(22.dp))
            }
            Spacer(Modifier.width(16.dp))
            Column(Modifier.weight(1f)) {
                if (n.title.isNotEmpty()) Text(n.title, color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                Text(n.message, color = if (n.title.isEmpty()) Color.White else TextDim, fontSize = 15.sp)
            }
        }
    }
}
