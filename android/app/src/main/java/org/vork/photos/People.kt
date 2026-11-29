package org.vork.photos

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/**
 * The people in the libraries shown (their contacts, ADR-0024), each with
 * their face and how many photos they're in; those in most photos first.
 */
@Composable
fun People(gallery: Gallery, open: (Person) -> Unit) {
    val counts = gallery.photos.flatMap { p -> p.people.map { it.id } }.groupingBy { it }.eachCount()
    val people = gallery.people.sortedWith(compareByDescending<Person> { counts[it.id] ?: 0 }.thenBy { it.name.lowercase() })
    Box(Modifier.fillMaxSize()) {
        if (people.isEmpty() && gallery.reading == null) {
            Text("No people yet. People are your contacts: photos say who's in them.", Modifier.padding(24.dp))
        }
        LazyVerticalGrid(columns = GridCells.Adaptive(104.dp), modifier = Modifier.fillMaxSize().padding(8.dp)) {
            items(people, key = { "${it.ns}/${it.id}" }) { person ->
                Column(Modifier.padding(6.dp).clickable { open(person) }, horizontalAlignment = Alignment.CenterHorizontally) {
                    Avatar(gallery, person, Modifier.fillMaxWidth().aspectRatio(1f))
                    Text(person.name, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center, modifier = Modifier.padding(top = 6.dp))
                    Text("${counts[person.id] ?: 0}", style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}

/** A person's face, round: cut from their profile photo, else their initial. */
@Composable
fun Avatar(gallery: Gallery, person: Person, modifier: Modifier = Modifier) {
    val face by produceState<Bitmap?>(Images.cachedFace(person, 256), person, gallery.photos.size) {
        value = Images.face(person, gallery.photos, 256)
    }
    Box(modifier.clip(CircleShape).background(MaterialTheme.colorScheme.secondaryContainer), contentAlignment = Alignment.Center) {
        val f = face
        if (f != null) {
            Image(f.asImageBitmap(), person.name, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
        } else {
            Text(person.name.take(1).uppercase(), style = MaterialTheme.typography.headlineMedium, color = MaterialTheme.colorScheme.onSecondaryContainer)
        }
    }
}
