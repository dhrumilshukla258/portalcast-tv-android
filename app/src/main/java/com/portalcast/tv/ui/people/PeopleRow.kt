package com.portalcast.tv.ui.people

import com.portalcast.tv.ui.Copy
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.tv.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Border
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Surface
import androidx.tv.material3.Text
import coil.compose.AsyncImage
import com.portalcast.tv.appContainer
import com.portalcast.tv.data.model.PersonHit
import com.portalcast.tv.ui.components.rememberImageUrl
import com.portalcast.tv.ui.theme.AppColors

private const val SHOWN = 20
private val FACE = 104.dp

/** The row's people per kind for this process: drawn at once when the page opens again. */
private val seen = HashMap<String, List<PersonHit>>()

/**
 * People in the middle of Home, Movies and Shows (the web app's PeopleRow): round photos, the
 * profile's own people first (what it watches now and watched lately; the server ranks them),
 * then the most popular. [kind]: null on Home (everyone), "movie" film people, "series" TV
 * people. A face opens the person; the last card opens everyone of that kind.
 */
@Composable
fun PeopleRow(
    kind: String?,
    onOpenPerson: (Int) -> Unit,
    onSeeAll: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val discover = LocalContext.current.appContainer.discoverRepository
    val key = kind ?: "all"
    var people by remember(key) { mutableStateOf(seen[key].orEmpty()) }
    LaunchedEffect(key) {
        discover.people("all", 1, kind).onSuccess { p ->
            val list = p.data.take(SHOWN)
            seen[key] = list
            people = list
        }
    }
    if (people.size < 4) return
    Column(modifier) {
        Box(Modifier.height(36.dp).padding(start = 48.dp), contentAlignment = Alignment.BottomStart) {
            Text(Copy.Cast.TITLE, style = MaterialTheme.typography.titleMedium, color = AppColors.Text, maxLines = 1)
        }
        LazyRow(
            contentPadding = PaddingValues(horizontal = 48.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            items(people, key = { it.id }) { p -> Face(p, onClick = { onOpenPerson(p.id) }) }
            item(key = "see-all") { SeeAll(onSeeAll) }
        }
    }
}

@Composable
private fun Face(person: PersonHit, onClick: () -> Unit) {
    val url = rememberImageUrl(person.photo)
    Column(Modifier.width(FACE), horizontalAlignment = Alignment.CenterHorizontally) {
        Surface(
            onClick = onClick,
            shape = ClickableSurfaceDefaults.shape(shape = CircleShape),
            scale = ClickableSurfaceDefaults.scale(focusedScale = 1.08f),
            border = ClickableSurfaceDefaults.border(focusedBorder = Border(BorderStroke(3.dp, AppColors.Focus), shape = CircleShape)),
            colors = ClickableSurfaceDefaults.colors(containerColor = AppColors.Surface, focusedContainerColor = AppColors.Surface),
            modifier = Modifier.size(FACE),
        ) {
            Box(Modifier.fillMaxSize().clip(CircleShape), contentAlignment = Alignment.Center) {
                if (url != null) {
                    AsyncImage(model = url, contentDescription = person.name, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                } else {
                    Text(person.name.split(" ").mapNotNull { it.firstOrNull()?.toString() }.take(2).joinToString(""), color = AppColors.TextMuted, style = MaterialTheme.typography.titleLarge)
                }
            }
        }
        Text(
            person.name,
            style = MaterialTheme.typography.bodySmall,
            color = AppColors.Text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(top = 8.dp),
        )
    }
}

@Composable
private fun SeeAll(onClick: () -> Unit) {
    Column(Modifier.width(FACE), horizontalAlignment = Alignment.CenterHorizontally) {
        Surface(
            onClick = onClick,
            shape = ClickableSurfaceDefaults.shape(shape = CircleShape),
            scale = ClickableSurfaceDefaults.scale(focusedScale = 1.08f),
            border = ClickableSurfaceDefaults.border(focusedBorder = Border(BorderStroke(3.dp, AppColors.Focus), shape = CircleShape)),
            colors = ClickableSurfaceDefaults.colors(containerColor = AppColors.GlassFill, focusedContainerColor = AppColors.GlassFillFocused),
            modifier = Modifier.size(FACE),
        ) {
            Box(Modifier.fillMaxSize().background(Color.Transparent), contentAlignment = Alignment.Center) {
                Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null, tint = AppColors.Text, modifier = Modifier.size(36.dp))
            }
        }
        Text("See all", style = MaterialTheme.typography.bodySmall, color = AppColors.TextMuted, maxLines = 1, modifier = Modifier.padding(top = 8.dp))
    }
}
