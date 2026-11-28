import { expect, test } from "@playwright/test"

test("changes the CPU window and keeps it when returning from backups", async ({ page }) => {
  await page.setViewportSize({ width: 390, height: 820 })
  await page.goto("/")
  await expect(page.getByText("Offline demo")).toBeVisible()
  await expect(page.getByText("Peak 73%")).toBeVisible()
  await page.getByRole("button", { name: "6h" }).click()
  await expect(page.getByRole("button", { name: "6h" })).toHaveAttribute("aria-pressed", "true")
  await expect(page.getByText("Peak 82%")).toBeVisible()
  await page.getByRole("button", { name: "View history" }).click()
  await expect(page.getByRole("heading", { name: "Backups", exact: true })).toBeVisible()
  await expect(page.getByRole("listitem")).toHaveCount(3)
  await expect(page.getByText("Failed")).toBeVisible()
  await page.getByRole("navigation").getByRole("button", { name: "Overview" }).click()
  await expect(page.getByText("Peak 82%")).toBeVisible()
})

test("renders without motion and without horizontal overflow at supported widths", async ({ page }) => {
  await page.emulateMedia({ reducedMotion: "reduce" })
  for (const width of [320, 390, 768]) {
    await page.setViewportSize({ width, height: 820 })
    await page.goto("/")
    await expect(page.getByRole("heading", { name: "CPU utilization" })).toBeVisible()
    await expect(page.locator(".bars span").first()).toHaveCSS("animation-name", "none")
    await expect(page.locator(".enter")).toHaveCSS("animation-name", "none")
    expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBe(width)
  }
})
