/**
 * 串行定时刷新器：上一轮结束后才安排下一轮，避免慢请求叠加。
 * task 返回 true 继续，返回 false 自动停止。
 */
export class SerialPoller {
  private timer: ReturnType<typeof setTimeout> | null = null
  private active = false
  private inFlight = false

  constructor(
    private readonly intervalMs: number,
    private readonly task: () => Promise<boolean>,
  ) {}

  start(): void {
    if (this.active) {
      return
    }
    this.active = true
    this.schedule()
  }

  stop(): void {
    this.active = false
    if (this.timer != null) {
      clearTimeout(this.timer)
      this.timer = null
    }
  }

  private schedule(): void {
    if (!this.active || this.inFlight) {
      return
    }
    this.timer = setTimeout(() => {
      this.timer = null
      void this.runOnce()
    }, this.intervalMs)
  }

  private async runOnce(): Promise<void> {
    if (!this.active || this.inFlight) {
      return
    }
    this.inFlight = true
    try {
      const keepGoing = await this.task()
      if (!keepGoing) {
        this.stop()
      }
    } finally {
      this.inFlight = false
      if (this.active) {
        this.schedule()
      }
    }
  }
}
