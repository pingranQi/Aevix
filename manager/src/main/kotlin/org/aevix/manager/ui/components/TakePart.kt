package org.aevix.manager.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.ui.semantics.Role
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.Forum
import androidx.compose.material.icons.rounded.RateReview
import androidx.compose.material.icons.rounded.Science
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import org.aevix.manager.R
import org.aevix.manager.data.github.GitHubRepository

/**
 * Where the page turns a reader into a participant.
 *
 * Four doors into the project, none of which needs an account to walk through: pull requests to
 * review, discussions to join, a canary build to test, and an issue to report. The first two open
 * GitHub in the built-in viewer; the last two open screens of their own.
 *
 * The canary door is the one that matters most for a project like this. Testing a CI build needs
 * no account, no Git and no code, so it is the lowest-friction way for an ordinary user to help —
 * and it is what actually catches regressions on the long tail of devices and ROMs before they
 * reach a release.
 */
@Composable
fun TakePartSection(
    modifier: Modifier = Modifier,
    onOpen: (String) -> Unit,
    onCanary: () -> Unit,
    onReport: () -> Unit,
) {
    Column(modifier = modifier.fillMaxWidth()) {
        Text(
            text = stringResource(R.string.home_contribute),
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.primary,
        )
        Spacer(Modifier.height(10.dp))

        // Cofflon-inspired grouped surface: actions read as one destination group,
        // while each cell remains independently accessible and clickable.
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(24.dp),
            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.34f),
            tonalElevation = 1.dp,
        ) {
            Column(Modifier.padding(8.dp)) {
                Row(
                    modifier = Modifier.height(IntrinsicSize.Min),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Door(
                        Icons.Rounded.RateReview,
                        stringResource(R.string.home_review_prs),
                        Modifier.weight(1f).fillMaxHeight(),
                    ) { onOpen(GitHubRepository.PULLS_URL) }
                    Box(
                        Modifier.width(1.dp).fillMaxHeight()
                            .background(MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f))
                    )
                    Door(
                        Icons.Rounded.Forum,
                        stringResource(R.string.home_discussions),
                        Modifier.weight(1f).fillMaxHeight(),
                    ) { onOpen(GitHubRepository.DISCUSSIONS_URL) }
                }
                Box(
                    Modifier.fillMaxWidth().padding(vertical = 4.dp).height(1.dp)
                        .background(MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f))
                )
                Row(
                    modifier = Modifier.height(IntrinsicSize.Min),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Door(
                        Icons.Rounded.Science,
                        stringResource(R.string.home_test_canary),
                        Modifier.weight(1f).fillMaxHeight(),
                        onClick = onCanary,
                    )
                    Box(
                        Modifier.width(1.dp).fillMaxHeight()
                            .background(MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f))
                    )
                    Door(
                        Icons.Rounded.BugReport,
                        stringResource(R.string.home_open_issue),
                        Modifier.weight(1f).fillMaxHeight(),
                        onClick = onReport,
                    )
                }
            }
        }
    }
}

@Composable
private fun Door(
    icon: ImageVector,
    label: String,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Row(
        modifier = modifier
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(20.dp),
        )
        Spacer(Modifier.width(10.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}
