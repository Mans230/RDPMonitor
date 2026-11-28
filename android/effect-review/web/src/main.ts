import { UiSchema } from "@effect/ui"
import { BrowserHost, Html } from "@effect/ui/html"
import { Effect, Layer, Schema } from "effect"
import "./style.css"

const windows = ["30m", "1h", "6h"] as const
const samples = {
  "30m": [31, 27, 34, 52, 63, 38, 46, 42],
  "1h": [18, 24, 24, 36, 28, 73, 59, 47, 31, 27, 34, 52, 63, 38, 46, 42],
  "6h": [21, 18, 26, 16, 29, 35, 79, 82, 53, 32, 26, 37, 60, 45, 43, 42]
}
const backups = [
  { date: "Nov 28, 02:00", result: "Completed", size: "4.8 GB" },
  { date: "Nov 27, 02:00", result: "Completed", size: "4.7 GB" },
  { date: "Nov 26, 02:00", result: "Failed", size: "—" }
] as const

const Message = UiSchema.TaggedEnum({
  WindowSelected: { window: Schema.Literals(windows) },
  PageSelected: { page: Schema.Literals(["Overview", "Backups"]) }
})

const Dashboard = Html.component({
  name: "HostDashboard",
  model: Schema.Struct({
    window: Schema.Literals(windows),
    page: Schema.Literals(["Overview", "Backups"])
  }),
  message: Message
}).make({
  init: () => ({ window: "1h", page: "Overview" }),
  update: {
    WindowSelected: ($, { window }) => $.evolve({ window }),
    PageSelected: ($, { page }) => $.evolve({ page })
  },
  view: (h, model) => {
    const readings = samples[model.window]
    const peak = Math.max(...readings)
    const latest = backups[0]
    const overview = model.page === "Overview"

    return h.div.class("shell").children(
      h.header.class("masthead").children(
        h.span.class("mark").attr("aria-hidden", "true").children("⌁"),
        h.span.class("product").children("RDPMonitor"),
        h.span.class("demo").children("Offline demo")
      ),
      h.main.children(
        h.div.class("heading").children(
          h.p.class("muted").children("Sample host · Windows"),
          h.h1.children(model.page)
        ),
        overview
          ? h.div.class("overview enter").children(
              h.section.class("panel cpu").children(
                h.div.class("chart-head").children(
                  h.h2.children("CPU utilization"),
                  h.div.class("range").attr("aria-label", "CPU history window").children(
                    ...windows.map((window) => h.button
                      .attr("aria-pressed", String(model.window === window))
                      .on("click", Message.WindowSelected({ window }))
                      .children(window))
                  )
                ),
                h.div.class("reading").children(
                  h.strong.children(readings[readings.length - 1] + "%"),
                  h.span.class("muted").children("Peak " + peak + "%")
                ),
                h.div.class("graph").attr("role", "img")
                  .attr("aria-label", "CPU history for " + model.window + ": " + readings.join(", ") + " percent")
                  .children(
                    h.div.class("axis").attr("aria-hidden", "true").children(
                      h.span.children("100%"), h.span.children("50%"), h.span.children("0%")
                    ),
                    h.div.class("plot").attr("aria-hidden", "true").children(
                      h.div.class("bars range-" + model.window).children(
                        ...readings.map((reading) => h.span
                          .attr("style", "--value:" + reading + "%")
                          .children())
                      )
                    )
                  ),
                h.div.class("time").children(h.span.children(model.window + " ago"), h.span.children("Snapshot"))
              ),
              h.section.class("panel facts").children(
                h.h2.children("Host summary"),
                h.dl.children(
                  h.div.children(h.dt.children("Uptime"), h.dd.children("12d 4h")),
                  h.div.children(h.dt.children("Memory"), h.dd.children("9.4 of 16 GB")),
                  h.div.children(h.dt.children("System drive"), h.dd.children("184 of 512 GB"))
                ),
                h.div.class("latest").children(
                  h.div.children(
                    h.h2.children("Latest backup"),
                    h.p.class("muted").children(latest.date + " · " + latest.result)
                  ),
                  h.button.class("action").on("click", Message.PageSelected({ page: "Backups" })).children("View history")
                )
              )
            )
          : h.section.class("panel backup-panel enter").children(
              h.h2.children("Recent backup runs"),
              h.p.class("muted").children(backups.length + " runs · Sample host time"),
              h.ul.children(
                ...backups.map((backup) => h.li.children(
                  h.div.children(
                    h.strong.children(backup.date),
                    h.span.class(backup.result === "Failed" ? "failed" : "muted").children(backup.result)
                  ),
                  h.span.class("size").children(backup.size)
                ))
              )
            )
      ),
      h.nav.attr("aria-label", "Sections").children(
        ...(["Overview", "Backups"] as const).map((page) => h.button
          .attr("aria-current", model.page === page ? "page" : "false")
          .on("click", Message.PageSelected({ page }))
          .children(page))
      )
    )
  }
})

const root = document.getElementById("app")
if (!root) throw new Error("Missing dashboard root")
Layer.launch(BrowserHost.mount(Dashboard, {}, root)).pipe(Effect.runFork)
