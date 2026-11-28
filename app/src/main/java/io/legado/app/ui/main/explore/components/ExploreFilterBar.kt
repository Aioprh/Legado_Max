package io.legado.app.ui.main.explore.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.legado.app.R

/**
 * 发现页筛选栏：搜索框 + 分组胶囊条。
 *
 * 分组胶囊只在书源确实存在分组时出现（第一项固定为“全部”），
 * 取代了旧版标题栏里藏得很深的分组子菜单。
 */
@Composable
internal fun ExploreFilterBar(
    modifier: Modifier = Modifier,
    query: String,
    groups: List<String>,
    selectedGroup: String?,
    onQueryChange: (String) -> Unit,
    onGroupSelect: (String?) -> Unit
) {
    Column(modifier = modifier.fillMaxWidth()) {
        ExploreSearchField(
            modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 2.dp),
            query = query,
            hint = stringResource(R.string.screen_find),
            onQueryChange = onQueryChange
        )

        if (groups.isNotEmpty()) {
            LazyRow(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 10.dp),
                contentPadding = PaddingValues(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                item(key = "explore_group_all") {
                    ExploreGroupChip(
                        text = stringResource(R.string.all),
                        selected = selectedGroup == null,
                        onClick = { onGroupSelect(null) }
                    )
                }
                items(groups, key = { it }) { group ->
                    ExploreGroupChip(
                        text = group,
                        selected = group == selectedGroup,
                        onClick = { onGroupSelect(group) }
                    )
                }
            }
        }
    }
}
