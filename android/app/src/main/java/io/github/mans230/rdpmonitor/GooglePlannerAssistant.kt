package io.github.mans230.rdpmonitor

import java.util.Locale
import kotlin.math.ln
import kotlin.math.sqrt

internal enum class PlannerTopic { INCIDENTS, CONTACT, RESOURCES, BACKUPS, EVENTS }

// A small nearest-centroid classifier trained once in memory from bundled examples.
// Only the public training phrases contribute to its weights. No user training or history.
internal object PlannerAssistant {
    private val training = mapOf(
        PlannerTopic.INCIDENTS to listOf(
            "show open incidents", "which alerts are critical", "active incident summary",
            "what issues are open", "unacknowledged alerts", "current warnings and problems",
            "list critical incidents", "what needs attention"
        ),
        PlannerTopic.CONTACT to listOf(
            "is the server online", "last seen", "why is it offline", "is it still reporting",
            "when did it last report", "is the connection down", "publisher contact status",
            "delayed readings", "last heartbeat", "is my vm reachable"
        ),
        PlannerTopic.RESOURCES to listOf(
            "how busy is the cpu", "show cpu usage", "memory usage", "how full is the disk",
            "disk space", "high ram usage", "processor load", "resource usage",
            "how much memory is used", "cpu ram and disk"
        ),
        PlannerTopic.BACKUPS to listOf(
            "when was the last backup", "did the restore drill pass", "backup failure",
            "last successful backup", "can i restore", "was recovery tested",
            "restore test result", "show backups", "failed backup"
        ),
        PlannerTopic.EVENTS to listOf(
            "what happened recently", "recent events", "show the timeline", "what changed",
            "latest activity", "recent changes", "event history", "what happened today"
        )
    )
    private val ignore = ("a an the this that i me my vm server it its when did does is was were are " +
        "what which how why can has have any of for on to and do in show list please tell give last " +
        "about still much there we").split(' ').toSet()
    private val word = Regex("[a-z]+")
    private fun tokens(text: String) = word.findAll(text.lowercase(Locale.ROOT))
        .map { it.value }.filterNot { it in ignore }.toSet()

    private val documents = training.mapValues { (_, examples) -> examples.map(::tokens) }
    private val idf = documents.values.flatten().let { docs ->
        docs.flatten().groupingBy { it }.eachCount().mapValues { (_, n) ->
            1.0 + ln((docs.size + 1.0) / (n + 1.0))
        }
    }

    private fun normalize(vector: Map<String, Double>): Map<String, Double> {
        val norm = sqrt(vector.values.sumOf { it * it })
        return vector.mapValues { it.value / norm }
    }

    private fun vector(words: Set<String>) = normalize(words.associateWith { idf.getValue(it) })

    private val centroids = documents.mapValues { (_, docs) ->
        val weights = mutableMapOf<String, Double>()
        docs.forEach { doc ->
            vector(doc).forEach { (term, weight) -> weights[term] = (weights[term] ?: 0.0) + weight }
        }
        normalize(weights)
    }

    fun classify(question: String): PlannerTopic? {
        if (question.length !in 1..160) return null
        val words = tokens(question)
        val known = words.intersect(idf.keys)
        if (known.isEmpty() || known.size * 2 < words.size) return null
        val query = vector(known)
        val ranked = centroids.map { (topic, center) ->
            topic to query.entries.sumOf { (term, weight) -> weight * (center[term] ?: 0.0) }
        }.sortedByDescending { it.second }
        val (topic, score) = ranked.first()
        // Cosine similarity and margin are heuristics, never a calibrated probability.
        val runnerUp = ranked[1].second
        return topic.takeIf { score >= 0.18 && runnerUp < 0.18 && score - runnerUp >= 0.12 }
    }

    fun answer(health: GoogleHealth, vm: String, question: String): String {
        val machine = health.machines[vm] ?: return "No health snapshot for this VM."
        val response = when (classify(question)) {
            PlannerTopic.INCIDENTS -> {
                val active = health.incidents.filter { it.vm == vm && it.resolved == null }
                    .sortedWith(compareByDescending<GoogleIncident> { it.critical }.thenByDescending { it.opened })
                buildString {
                    append("Open incidents · ${machine.openCount}")
                    for (issue in active.take(3)) {
                        val severity = if (issue.critical) "Critical" else "Warning"
                        val state = if (issue.acknowledged == null) "unacknowledged" else "acknowledged"
                        append("\n$severity · $state · ${plannerTime(issue.opened)}\n${issue.title.take(160)}")
                    }
                    if (machine.openCount > 3) append("\nShowing up to three. See the inbox for details.")
                    if (active.size != machine.openCount) append("\nIncident details are incomplete.")
                }
            }
            PlannerTopic.CONTACT -> "Reporting · ${machine.contact.label}\nLast seen · ${plannerTime(machine.lastSeen)}" +
                "\nMissing readings cannot establish whether Windows stopped."
            PlannerTopic.RESOURCES -> with(machine) {
                "CPU · ${reading(cpu)}\nRAM · ${reading(ram)}\nFullest disk · ${reading(disk)}" +
                    "\nLast seen · ${plannerTime(lastSeen)}"
            }
            PlannerTopic.BACKUPS -> machine.backup.summary()
            PlannerTopic.EVENTS -> health.events.asSequence().filter { it.vm == vm }
                .sortedByDescending { it.at }.take(3)
                .joinToString("\n") { "${plannerTime(it.at)} · ${it.title.take(160)}" }
                .ifEmpty { "No recorded events in this snapshot." }
            null -> return "I’m unsure. Ask about one topic at a time, such as open incidents, CPU usage, last seen, backups or recent events."
        }
        return "${machine.name} · Snapshot ${plannerTime(health.now)}\n$response"
    }
}
