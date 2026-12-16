package com.ogh.shared.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ogh.shared.ui.theme.OghColors
import com.ogh.shared.domain.Destination
import kotlinx.coroutines.flow.drop

/**
 * Screen for adding or editing an RTMP destination.
 *
 * Collects validated connection details and an identifying color for one
 * user-managed RTMP endpoint.
 */
@Composable
fun DestinationFormScreen(
    existing: Destination? = null,
    onSubmit: (
        existing: Destination?,
        name: String,
        url: String,
        key: String,
        colorHex: String,
    ) -> String?,
    onBack: () -> Unit,
) {
    val isEditing = existing != null
    val formKey = existing?.id

    // Generate a random name for new destinations
    val defaultName = remember(formKey) {
        val adjectives = listOf("Red", "Blue", "Fast", "Chill", "Live", "Night", "Epic", "Pixel")
        val nouns = listOf("Stream", "Cast", "Wave", "Beam", "Flow", "Pulse", "Feed", "Link")
        "${adjectives.random()} ${nouns.random()}"
    }

    val nameState = key(formKey) { rememberTextFieldState(existing?.name ?: defaultName) }
    // Keep URL and stream key non-saveable so Android's saved-state bundle never retains credentials.
    val urlState = remember(formKey) { TextFieldState(existing?.rtmpUrl.orEmpty()) }
    val keyState = remember(formKey) { TextFieldState(existing?.streamKey.orEmpty()) }
    var colorHex by remember(formKey) {
        mutableStateOf(existing?.colorHex ?: Destination.DEFAULT_COLOR_HEX)
    }
    var errorMessage by remember(formKey) { mutableStateOf<String?>(null) }

    LaunchedEffect(nameState, urlState, keyState) {
        snapshotFlow {
            Triple(
                nameState.text.toString(),
                urlState.text.toString(),
                keyState.text.toString(),
            )
        }
            .drop(1)
            .collect { errorMessage = null }
    }

    val colorOptions = listOf(
        Destination.DEFAULT_COLOR_HEX,
        "#F43F9E",
        "#10B981",
        "#F59E0B",
        "#3B82F6",
        "#EF4444",
    )

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "←",
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier
                        .size(48.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .clickable { onBack() }
                        .wrapContentSize(Alignment.Center),
                )
                Spacer(Modifier.width(12.dp))
                Text(
                    text = if (isEditing) "Edit Destination" else "Add Destination",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            Spacer(Modifier.height(4.dp))

            // Connection section
            Text(
                text = "CONNECTION",
                style = MaterialTheme.typography.labelSmall,
                color = OghColors.OnSurfaceMuted,
                letterSpacing = 1.sp,
            )

            OutlinedTextField(
                state = nameState,
                label = { Text("Destination Name") },
                placeholder = { Text("e.g. YouTube, Twitch, Kick") },
                lineLimits = TextFieldLineLimits.SingleLine,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(8.dp),
                colors = formFieldColors(),
            )

            OutlinedTextField(
                state = urlState,
                label = { Text("RTMP URL") },
                placeholder = { Text("rtmp://a.rtmp.youtube.com/live2") },
                lineLimits = TextFieldLineLimits.SingleLine,
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Uri,
                    imeAction = ImeAction.Next,
                ),
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(8.dp),
                colors = formFieldColors(),
            )

            OutlinedSecureTextField(
                state = keyState,
                label = { Text("Stream Key") },
                placeholder = { Text("xxxx-xxxx-xxxx-xxxx") },
                textObfuscationMode = TextObfuscationMode.Hidden,
                keyboardOptions = KeyboardOptions(
                    autoCorrectEnabled = false,
                    keyboardType = KeyboardType.Password,
                    imeAction = ImeAction.Next,
                ),
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(8.dp),
                colors = formFieldColors(),
            )

            Spacer(Modifier.height(4.dp))

            // Color
            Text(
                text = "COLOR",
                style = MaterialTheme.typography.labelSmall,
                color = OghColors.OnSurfaceMuted,
                letterSpacing = 1.sp,
            )
            Row(
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                colorOptions.forEach { hex ->
                    val color = colorFromHex(hex, OghColors.Violet)
                    val isSelected = hex == colorHex

                    Surface(
                        modifier = Modifier
                            .size(48.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .clickable { colorHex = hex },
                        shape = RoundedCornerShape(8.dp),
                        color = color,
                        border = if (isSelected) {
                            ButtonDefaults.outlinedButtonBorder(enabled = true)
                        } else null,
                    ) {
                        if (isSelected) {
                            Box(contentAlignment = Alignment.Center) {
                                Text("✓", color = Color.White)
                            }
                        }
                    }
                }
            }

            // Error
            errorMessage?.let {
                Text(
                    text = it,
                    style = MaterialTheme.typography.bodyMedium,
                    color = OghColors.Error,
                )
            }

            Spacer(Modifier.height(8.dp))

            // Save button
            Button(
                onClick = {
                    val error = onSubmit(
                        existing,
                        nameState.text.toString(),
                        urlState.text.toString(),
                        keyState.text.toString(),
                        colorHex,
                    )
                    if (error != null) {
                        errorMessage = error
                    } else {
                        onBack()
                    }
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(56.dp)
                    .semantics { contentDescription = "Submit Destination" },
                shape = RoundedCornerShape(8.dp),
                colors = ButtonDefaults.buttonColors(containerColor = OghColors.Violet),
                contentPadding = PaddingValues(vertical = 16.dp),
            ) {
                Text(
                    text = if (isEditing) "Save Changes" else "Add Destination",
                    style = MaterialTheme.typography.labelLarge,
                    color = Color.White,
                )
            }

            Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable
private fun formFieldColors() = OutlinedTextFieldDefaults.colors(
    focusedBorderColor = OghColors.Violet,
    unfocusedBorderColor = OghColors.Outline,
    focusedLabelColor = OghColors.VioletLight,
    unfocusedLabelColor = OghColors.OnSurfaceMuted,
    cursorColor = OghColors.Violet,
)
