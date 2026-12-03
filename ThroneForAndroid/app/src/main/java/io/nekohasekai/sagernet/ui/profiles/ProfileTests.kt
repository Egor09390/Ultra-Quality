package io.nekohasekai.sagernet.ui.profiles

import com.google.android.material.dialog.MaterialAlertDialogBuilder
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.bg.test.TestSpec
import io.nekohasekai.sagernet.bg.test.QualityStore
import io.nekohasekai.sagernet.database.GroupRepo
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.database.ProfileManager
import io.nekohasekai.sagernet.ktx.snackbar
import io.nekohasekai.sagernet.ui.ConfigurationFragment
import io.nekohasekai.sagernet.ui.test.TestSessionClient

/**
 * The test entry points of the profiles screen (desktop TestRunner scopes: group, selection, one profile); the
 * running connection's speed test is on the stats bar's long-press menu (MainActivity).
 */
internal object ProfileTests {

    /** Url Test / Speedtest / Resolve out IP for the group, in list order. */
    fun startGroup(host: ConfigurationFragment, kind: Int, groupId: Long) {
        confirmSpeed(host, kind, many = true) { TestSessionClient.startGroup(kind, groupId) }
    }

    /** Selected profiles (or one); [groupId] lets the panel offer "Sort" afterwards. */
    fun startProfiles(host: ConfigurationFragment, kind: Int, ids: List<Long>, groupId: Long) {
        if (ids.isEmpty()) return
        confirmSpeed(host, kind, many = ids.size > 1) { TestSessionClient.startProfiles(kind, ids, groupId) }
    }

    fun qualityMenu(host: ConfigurationFragment, groupId: Long) {
        host.launchIo {
            val all = ProfileManager.getProfiles(GroupRepo.ids().flatMap(ProfileManager::memberIds).distinct())
                .filter { it.type != "autoselector" }
            val current = all.filter { it.groupId == groupId }
            val previous = runCatching { QualityStore.load() }.getOrNull()
            val results = all.map { row -> row to runCatching { QualityStore.summary(row) }.getOrNull() }
            val candidates = results.map { (row, summary) -> row to summary?.transport }
            host.onUi {
                val actions = linkedMapOf<String, () -> Unit>(
                    "Быстро проверить группу (${current.size})" to { confirmQuality(host, current, false) },
                    "Проверить все ${all.size}" to { confirmQuality(host, all, false) },
                    "Глубоко проверить выбранные" to { pickQuality(host, candidates) },
                    "Глубоко проверить все ${all.size}" to { confirmQuality(host, all, true) },
                    "Сравнить глубокие замеры" to { compareQuality(host, results) },
                )
                if (previous?.unfinished == true) {
                    actions["Продолжить · ${previous.finished}/${previous.items.size}"] = {
                        val ids = previous.items.filter {
                            it.status in setOf(QualityStore.QUEUED, QualityStore.PREPARING, QualityStore.MEASURING)
                        }.map { it.id }.toLongArray()
                        report(host, TestSessionClient.start(TestSpec(TestSpec.KIND_QUALITY, ids,
                            qualityDeep = previous.deep, qualityResume = true)))
                    }
                }
                val state = previous?.let {
                    val prefix = if (it.unfinished && it.status == QualityStore.QUEUED && !host.testState.running)
                        "Предыдущий запуск прерван · " else ""
                    prefix + it.progress()
                }
                MaterialAlertDialogBuilder(host.requireContext())
                    .setTitle(listOfNotNull("Качество соединения", state).joinToString("\n"))
                    .setItems(actions.keys.toTypedArray()) { _, index -> actions.values.elementAt(index)() }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            }
        }
    }

    private fun compareQuality(host: ConfigurationFragment, profiles: List<Pair<ProxyEntity, QualityStore.Summary?>>) {
        val ranked = profiles.mapNotNull { (profile, result) ->
            val score = result?.reference ?: return@mapNotNull null
            Triple(profile, result, score)
        }.sortedByDescending { it.third }
        val blocks = mutableListOf<MutableList<Triple<ProxyEntity, QualityStore.Summary, Int>>>()
        for (row in ranked) {
            val group = blocks.lastOrNull()
            if (group != null && group.first().third - row.third <= 3) group.add(row)
            else blocks.add(mutableListOf(row))
        }
        val text = if (blocks.isEmpty()) {
            "Подтверждённых глубоких замеров в текущем контексте сети нет."
        } else blocks.mapIndexed { index, rows ->
            val low = rows.last().third
            val high = rows.first().third
            val range = if (low == high) "$high" else "$low–$high"
            val names = rows.sortedBy { it.first.displayName() }.joinToString("\n") { (profile, result) ->
                val note = when {
                    result.severe -> " · 🔴 недавний обрыв"
                    result.count < 3 -> " · предварительно"
                    index == 0 -> " · рекомендуемый"
                    else -> ""
                }
                "${profile.displayName()}$note"
            }
            "$range/100\n$names"
        }.joinToString("\n\n")
        MaterialAlertDialogBuilder(host.requireContext())
            .setTitle("Ориентиры профилей")
            .setMessage(text)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun pickQuality(host: ConfigurationFragment, profiles: List<Pair<ProxyEntity, Int?>>) {
        if (profiles.isEmpty()) return
        val best = profiles.mapNotNull { it.second }.maxOrNull()
        val ordered = profiles.sortedByDescending { it.second ?: -1 }
        val selected = BooleanArray(ordered.size) { i ->
            val score = ordered[i].second
            score == null || best == null || score >= best - 10
        }
        MaterialAlertDialogBuilder(host.requireContext())
            .setTitle("Выберите профили для глубокого теста")
            .setMultiChoiceItems(ordered.map { (profile, score) ->
                "${profile.displayName()} · ${score?.let { "$it предварительно" } ?: "нет оценки"}"
            }.toTypedArray(), selected) { _, index, checked -> selected[index] = checked }
            .setPositiveButton(android.R.string.ok) { _, _ ->
                confirmQuality(host, ordered.filterIndexed { index, _ -> selected[index] }.map { it.first }, true)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun confirmQuality(host: ConfigurationFragment, profiles: List<ProxyEntity>, deep: Boolean) {
        if (profiles.isEmpty()) return
        val count = profiles.size
        val from = (count * (if (deep) 90 else 15) + 59) / 60
        val until = (count * (if (deep) 121 else 26) + 59) / 60
        val traffic = if (deep) "${count * 4} МиБ" else "${count * 256} КиБ"
        MaterialAlertDialogBuilder(host.requireContext())
            .setTitle(if (deep) "Глубокая проверка" else "Быстрая проверка")
            .setMessage("$count профилей · примерно $from–$until мин плюс подготовка · до $traffic прикладных данных")
            .setPositiveButton(R.string.profiles_test_start) { _, _ ->
                report(host, TestSessionClient.start(TestSpec(TestSpec.KIND_QUALITY,
                    profiles.map { it.id }.toLongArray(), qualityDeep = deep)))
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** Speed tests of more than one profile ask first: they move a lot of data. */
    private fun confirmSpeed(host: ConfigurationFragment, kind: Int, many: Boolean, start: () -> Boolean) {
        if (kind != TestSpec.KIND_SPEED || !many) return report(host, start())
        MaterialAlertDialogBuilder(host.requireContext())
            .setTitle(R.string.speed_test_confirm_title)
            .setMessage(R.string.speed_test_confirm_message)
            .setPositiveButton(R.string.profiles_test_start) { _, _ -> report(host, start()) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** Service Check Group: the group's members, counted like the selection (desktop group->Profiles()). */
    fun startServiceGroup(host: ConfigurationFragment, groupId: Long) {
        host.launchIo {
            val count = ProfileManager.memberIds(groupId).size
            host.onUi {
                confirmService(this, count) { TestSessionClient.startGroup(TestSpec.KIND_SERVICE, groupId) }
            }
        }
    }

    /** Service Check of the selected profiles (or one). */
    fun startServiceProfiles(host: ConfigurationFragment, ids: List<Long>, groupId: Long) {
        if (ids.isEmpty()) return
        confirmService(host, ids.size) { TestSessionClient.startProfiles(TestSpec.KIND_SERVICE, ids, groupId) }
    }

    /** startServiceChecks (mainwindow_setup.cpp): refused above the runner's limit, asked first above 20 profiles. */
    private fun confirmService(host: ConfigurationFragment, count: Int, start: () -> Boolean) {
        val context = host.requireContext()
        when {
            count > TestSpec.SERVICE_MAX_PROFILES -> MaterialAlertDialogBuilder(context)
                .setTitle(R.string.service_check)
                .setMessage(context.getString(R.string.service_check_too_many, TestSpec.SERVICE_MAX_PROFILES))
                .setPositiveButton(android.R.string.ok, null)
                .show()

            count > TestSpec.SERVICE_CONFIRM_ABOVE -> MaterialAlertDialogBuilder(context)
                .setTitle(R.string.service_check)
                .setMessage(context.getString(R.string.service_check_confirm, count))
                .setPositiveButton(R.string.profiles_test_start) { _, _ -> report(host, start()) }
                .setNegativeButton(android.R.string.cancel, null)
                .show()

            else -> report(host, start())
        }
    }

    private fun report(host: ConfigurationFragment, started: Boolean) {
        if (!started) host.snackbar(R.string.profiles_test_busy).show()
    }
}
