package androidx.compose.ui.platform

/** A host with the same package boundary as ComposeView, without a Compose dependency. */
internal class TestComposeHost(context: android.content.Context) : android.view.View(context)
