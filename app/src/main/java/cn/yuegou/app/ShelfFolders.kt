package cn.yuegou.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import cn.yuegou.storage.AuthorizedRoot

@Composable internal fun ShelfFolders(roots: List<AuthorizedRoot>, back: () -> Unit, add: () -> Unit,
    refresh: (AuthorizedRoot) -> Unit, reauthorize: (AuthorizedRoot) -> Unit, remove: (AuthorizedRoot) -> Unit) {
    var confirm by remember { mutableStateOf<AuthorizedRoot?>(null) }
    Column(Modifier.fillMaxSize().padding(horizontal = 24.dp, vertical = 12.dp)) {
        TextButton(onClick = back) { Text("返回") }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("目录管理", Modifier.weight(1f), style = MaterialTheme.typography.headlineMedium)
            TextButton(onClick = add) { Text("添加目录") }
        }
        Text("只查找你授权的目录及其子目录。扫描不会复制 PDF。", Modifier.padding(vertical = 8.dp))
        HorizontalDivider()
        if (roots.isEmpty()) Text("尚未添加目录", Modifier.padding(vertical = 16.dp))
        LazyColumn(Modifier.weight(1f)) {
            items(roots, key = { it.uri.toString() }) { root ->
                Column(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
                    Text(root.name, style = MaterialTheme.typography.titleMedium)
                    Text(
                        if (root.authorized) "已授权" else "授权已失效，无法访问",
                        color = if (root.authorized) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Row {
                        if (root.authorized) {
                            TextButton(onClick = { refresh(root) }) { Text("重新扫描") }
                        } else {
                            TextButton(onClick = { reauthorize(root) }) { Text("重新授权") }
                        }
                        TextButton(onClick = { confirm = root }) { Text("移除目录") }
                    }
                }
                HorizontalDivider()
            }
        }
    }
    confirm?.let { root ->
        AlertDialog(
            onDismissRequest = { confirm = null }, title = { Text("移除目录") },
            text = { Text("将移除「${root.name}」的授权和索引，不会删除原文件或已保存的本地副本。") },
            confirmButton = { TextButton(onClick = {
                confirm = null
                remove(root)
            }) { Text("移除") } },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text("取消") } },
        )
    }
}
