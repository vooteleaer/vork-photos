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
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.TextButton
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import kotlinx.coroutines.launch
import org.json.JSONArray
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
    // Those named first, then groups of faces found alike, each by how many photos.
    val people = gallery.people.sortedWith(compareBy<Person> { it.unnamed }.thenByDescending { counts[it.id] ?: 0 }.thenBy { it.name.lowercase() })
    Box(Modifier.fillMaxSize()) {
        if (people.isEmpty() && gallery.reading == null) {
            Text("No people yet. People are your contacts: photos say who's in them.", Modifier.padding(24.dp))
        }
        LazyVerticalGrid(columns = GridCells.Adaptive(104.dp), modifier = Modifier.fillMaxSize().padding(8.dp)) {
            items(people, key = { "${it.ns}/${it.id}" }) { person ->
                Column(Modifier.padding(6.dp).clickable { open(person) }, horizontalAlignment = Alignment.CenterHorizontally) {
                    Avatar(gallery, person, Modifier.fillMaxWidth().aspectRatio(1f))
                    Text(if (person.unnamed) "Unnamed" else person.name, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center, modifier = Modifier.padding(top = 6.dp))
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
            Text(if (person.unnamed) "?" else person.name.take(1).uppercase(), style = MaterialTheme.typography.headlineMedium, color = MaterialTheme.colorScheme.onSecondaryContainer)
        }
    }
}

/**
 * Naming a person (or renaming one): on their record and the photos they're
 * in. A name someone else here has already: the same person? Then they're
 * merged into that one (their photos tagged with them, this one gone).
 */
@Composable
fun NamePerson(gallery: Gallery, person: Person, onDismiss: () -> Unit, done: (Person) -> Unit) {
    val scope = rememberCoroutineScope()
    var name by remember { mutableStateOf(if (person.unnamed) "" else person.name) }
    var same by remember { mutableStateOf<Person?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    val libraries = JSONArray(gallery.shown).toString()
    fun rename() {
        busy = true
        scope.launch {
            val e = core { Core.renamePerson(libraries, person.json().toString(), name.trim()) }
            busy = false
            if (e.isEmpty()) done(person.copy(name = name.trim())) else error = e
        }
    }
    fun merge(into: Person) {
        busy = true
        scope.launch {
            val e = core { Core.mergePerson(libraries, person.json().toString(), into.json().toString()) }
            busy = false
            if (e.isEmpty()) done(into) else error = e
        }
    }
    val other = same
    if (other != null) {
        AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text("${other.name} is here already") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Avatar(gallery, person, Modifier.size(64.dp))
                        Avatar(gallery, other, Modifier.size(64.dp))
                    }
                    Text("The same person? Their photos are then all ${other.name}'s, as one person. Someone else of that name: keep them apart.")
                    if (error.isNotEmpty()) Text(error, color = MaterialTheme.colorScheme.error)
                }
            },
            confirmButton = { Button(enabled = !busy, onClick = { merge(other) }) { Text("Same person") } },
            dismissButton = { TextButton(enabled = !busy, onClick = { rename() }) { Text("Someone else") } },
        )
        return
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (person.unnamed) "Who is this?" else "Rename") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(value = name, onValueChange = { name = it }, label = { Text("Name") }, singleLine = true)
                // Others of a name like it: one tap says it's them.
                val typed = name.trim()
                val like = if (typed.length < 2) emptyList() else gallery.people.filter { it.id != person.id && !it.unnamed && it.name.contains(typed, ignoreCase = true) }.take(4)
                like.forEach { p ->
                    Row(Modifier.fillMaxWidth().clickable { same = p; name = p.name }.padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Avatar(gallery, p, Modifier.size(36.dp))
                        Text(p.name)
                    }
                }
                if (error.isNotEmpty()) Text(error, color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = {
            Button(enabled = name.isNotBlank() && !busy, onClick = {
                val match = gallery.people.firstOrNull { it.id != person.id && it.name.equals(name.trim(), ignoreCase = true) }
                if (match != null) same = match else rename()
            }) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
