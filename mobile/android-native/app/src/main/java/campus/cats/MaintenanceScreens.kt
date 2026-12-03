package campus.cats

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.font.FontWeight
import androidx.navigation.NavHostController
import org.json.JSONObject

@Composable
internal fun ReviewScreen(vm: CampusViewModel, nav: NavHostController, notice: (String) -> Unit) {
    if (vm.user?.text("role") != "reviewer") {
        Page { Heading("档案维护", "此处仅供档案维护员使用。") }
        return
    }
    val action = rememberAction(notice)
    DataPage(vm, "/review") { review ->
        Page {
            Heading("档案维护", "维护历史待辨认记录、别名和校园区域。")
            val sightings = review.items("sightings")
            if (sightings.isEmpty()) Text("暂无历史待辨认记录。")
            sightings.forEach { item ->
                val sighting = item.optLong("id")
                var intent by rememberSaveable(sighting) { mutableStateOf("match") }
                var subject by rememberSaveable(sighting) { mutableStateOf("") }
                var reason by rememberSaveable(sighting) { mutableStateOf("") }
                var matches by remember(sighting) { mutableStateOf(emptyList<JSONObject>()) }
                Panel {
                    Heading("目击 #$sighting", item.text("area"))
                    CampusPhoto(vm, "/media/crop/$sighting.jpg", "待辨认照片")
                    TextButton(enabled = !action.busy, onClick = {
                        action.run { matches = vm.api.json("/review/$sighting/similar").items("sightings") }
                    }) { Text("找相似待辨认照片") }
                    matches.forEach { match ->
                        Text("#${match.optLong("id")} · ${match.text("area")}")
                        CampusPhoto(vm, match.text("photo_url"), "相似待辨认照片")
                    }
                    InlineActions {
                        listOf("match" to "关联", "new" to "建档", "reject" to "退回").forEach { (type, label) ->
                            FilterChip(intent == type, { intent = type; subject = "" }, { Text(label) })
                        }
                    }
                    if (intent != "reject") Entry(if (intent == "match") "已有猫档案编号" else "新猫名称", subject) { subject = it }
                    Entry("维护说明", reason) { reason = it }
                    Button(enabled = !action.busy && reason.isNotBlank() && when (intent) {
                        "match" -> (subject.toLongOrNull() ?: 0) > 0
                        "new" -> subject.isNotBlank()
                        else -> true
                    }, onClick = {
                        action.run {
                            val payload = jsonOf("action" to intent, "reason" to reason.trim())
                            if (intent == "match") payload.put("cat_id", subject.toLong())
                            if (intent == "new") {
                                payload.put("name", subject.trim())
                                payload.put("catalog_revision", review.get("catalog_revision"))
                            }
                            vm.api.json("/review/$sighting", payload)
                            vm.refresh()
                        }
                    }) { Text("确认处理") }
                }
            }
            review.items("aliases").forEach { alias ->
                val id = alias.optLong("id")
                Panel {
                    Text("${alias.text("cat_name")} · ${alias.text("name")}", fontWeight = FontWeight.SemiBold)
                    InlineActions {
                        listOf(true to "批准", false to "驳回").forEach { (approve, label) ->
                            OutlinedButton(enabled = !action.busy, onClick = {
                                action.run {
                                    vm.api.json("/aliases/$id/review", jsonOf("approve" to approve))
                                    vm.refresh()
                                }
                            }) { Text(label) }
                        }
                    }
                }
            }
            val areas = review.optJSONObject("areas")?.strings("canonical").orEmpty()
            var area by rememberSaveable { mutableStateOf("") }
            Panel {
                Text("校园区域", fontWeight = FontWeight.SemiBold)
                Entry("区域名称", area) { area = it }
                Button(enabled = !action.busy && area.isNotBlank(), onClick = {
                    action.run {
                        vm.api.json("/areas", jsonOf("action" to "add", "name" to area.trim()))
                        area = ""
                        vm.refresh()
                    }
                }) { Text("添加") }
                areas.forEach { name ->
                    TextButton(enabled = !action.busy, onClick = {
                        action.run {
                            vm.api.json("/areas", jsonOf("action" to "remove", "name" to name))
                            vm.refresh()
                        }
                    }) { Text("移除「$name」") }
                }
            }
            TextButton(onClick = { nav.open("atlas") }) { Text("打开猫咪图鉴") }
        }
    }
}

@Composable
internal fun CatMaintenance(vm: CampusViewModel, nav: NavHostController, cat: JSONObject, notice: (String) -> Unit) {
    var expanded by rememberSaveable(cat.optLong("id")) { mutableStateOf(false) }
    val action = rememberAction(notice)
    val id = cat.optLong("id")
    Panel {
        TextButton(onClick = { expanded = !expanded }) { Text(if (expanded) "收起档案维护" else "维护猫咪档案") }
        if (expanded) {
            var name by rememberSaveable(id) { mutableStateOf(cat.text("name")) }
            var coat by rememberSaveable(id) { mutableStateOf(cat.text("coat")) }
            var sex by rememberSaveable(id) { mutableStateOf(cat.text("sex").ifBlank { "unknown" }) }
            var neutered by rememberSaveable(id) { mutableStateOf(cat.text("neutered").ifBlank { "unknown" }) }
            var care by rememberSaveable(id) { mutableStateOf(cat.text("care_status").ifBlank { "school" }) }
            var temperament by rememberSaveable(id) { mutableStateOf(cat.text("temperament")) }
            var breed by rememberSaveable(id) { mutableStateOf(cat.text("breed")) }
            var evidence by rememberSaveable(id) { mutableStateOf(cat.text("evidence")) }
            Entry("猫名", name) { name = it }
            Entry("花色", coat) { coat = it }
            OptionPicker("性别", sex, mapOf("unknown" to "未知", "female" to "母", "male" to "公")) { sex = it }
            OptionPicker("绝育", neutered, mapOf("unknown" to "未知", "neutered" to "已绝育", "intact" to "未绝育")) { neutered = it }
            OptionPicker("照护状态", care, mapOf(
                "school" to "在校", "attention" to "待关注", "adopted" to "已领养", "memorial" to "纪念"
            )) { care = it }
            Entry("性格描述", temperament) { temperament = it }
            Button(enabled = !action.busy && name.isNotBlank(), onClick = {
                action.run {
                    vm.api.json("/cats/$id/profile", jsonOf(
                        "name" to name.trim(), "coat" to coat.trim(), "temperament" to temperament.trim(),
                        "sex" to sex, "neutered" to neutered, "care_status" to care
                    ))
                    vm.refresh()
                }
            }) { Text("保存档案") }
            Entry("品种（留空表示撤回认证）", breed) { breed = it }
            Entry("品种认证依据", evidence, singleLine = false) { evidence = it }
            OutlinedButton(enabled = !action.busy && (breed.isBlank() || evidence.isNotBlank()), onClick = {
                action.run {
                    vm.api.json("/cats/$id/breed", jsonOf("breed" to breed.trim(), "evidence" to evidence.trim()))
                    vm.refresh()
                }
            }) { Text("保存品种认证") }
            if (cat.optLong("cover_sighting_id") > 0) TextButton(enabled = !action.busy, onClick = {
                action.run {
                    vm.api.json("/cats/$id/profile", jsonOf("cover_sighting_id" to null, "reason" to "恢复最新照片为封面"))
                    vm.refresh()
                }
            }) { Text("恢复默认封面") }
            MergeProfiles(vm, nav, id, notice)
        }
    }
}

@Composable
private fun OptionPicker(label: String, selection: String, values: Map<String, String>, choose: (String) -> Unit) {
    var menu by remember { mutableStateOf(false) }
    androidx.compose.foundation.layout.Box {
        OutlinedButton(onClick = { menu = true }) { Text(label + " · " + values[selection].orEmpty()) }
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            values.forEach { (value, name) ->
                DropdownMenuItem(text = { Text(name) }, onClick = { choose(value); menu = false })
            }
        }
    }
}

@Composable
private fun MergeProfiles(vm: CampusViewModel, nav: NavHostController, id: Long, notice: (String) -> Unit) {
    var showing by rememberSaveable(id) { mutableStateOf(false) }
    var target by rememberSaveable(id) { mutableStateOf("") }
    var reason by rememberSaveable(id) { mutableStateOf("") }
    val action = rememberAction(notice)
    TextButton(onClick = { showing = true }) { Text("合并到另一份档案") }
    if (!showing) return
    val targetId = target.trim().toLongOrNull() ?: 0
    AlertDialog(
        onDismissRequest = { if (!action.busy) showing = false },
        title = { Text("合并猫咪档案") },
        text = {
            androidx.compose.foundation.layout.Column {
                Text("确认同一只猫后，再将当前档案的目击和别名合并到目标档案。")
                Entry("目标档案编号", target) { target = it }
                Entry("合并原因", reason) { reason = it }
            }
        },
        confirmButton = {
            TextButton(enabled = !action.busy && targetId > 0 && targetId != id && reason.isNotBlank(), onClick = {
                action.run {
                    vm.api.json("/cats/$id/merge", jsonOf("target_id" to targetId, "reason" to reason.trim()))
                    showing = false
                    notice("档案已合并。")
                    vm.refresh()
                    nav.popBackStack()
                    nav.open("cat/$targetId")
                }
            }) { Text("确认合并") }
        },
        dismissButton = { TextButton(enabled = !action.busy, onClick = { showing = false }) { Text("取消") } }
    )
}

@Composable
internal fun SightingMaintenance(vm: CampusViewModel, cat: Long, sighting: Long, notice: (String) -> Unit) {
    val action = rememberAction(notice)
    var reopen by rememberSaveable(sighting) { mutableStateOf(false) }
    var reason by rememberSaveable(sighting) { mutableStateOf("") }
    InlineActions {
        TextButton(enabled = !action.busy, onClick = {
            action.run {
                vm.api.json("/cats/$cat/profile", jsonOf("cover_sighting_id" to sighting, "reason" to "设置精选封面照"))
                vm.refresh()
            }
        }) { Text("设为封面") }
        TextButton(enabled = !action.busy, onClick = { reopen = true }) { Text("退回辨认") }
    }
    if (reopen) AlertDialog(
        onDismissRequest = { if (!action.busy) reopen = false },
        title = { Text("将这条目击退回辨认？") },
        text = { Entry("退回原因", reason) { reason = it } },
        confirmButton = {
            TextButton(enabled = !action.busy && reason.isNotBlank(), onClick = {
                action.run {
                    vm.api.json("/review/$sighting", jsonOf("action" to "reopen", "reason" to reason.trim()))
                    reopen = false
                    reason = ""
                    notice("目击已退回辨认。")
                    vm.refresh()
                }
            }) { Text("确认退回") }
        },
        dismissButton = { TextButton(enabled = !action.busy, onClick = { reopen = false }) { Text("取消") } }
    )
}
