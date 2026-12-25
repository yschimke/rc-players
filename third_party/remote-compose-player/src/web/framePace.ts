// LOCAL (rc-players): how often a card moved only by time is drawn.

/** A page slower than this many milliseconds a frame is late. */
const LATE = 22;
/** A page this fast can try drawing its moving cards more often again. */
const ON_TIME = 18;
/** At most every fourth frame: slower no longer reads as movement. */
const SLOWEST = 4;
/** Frames averaged into one reading. */
const READING = 20;
/** Readings on time before a page tries drawing more often again, at first and at most. */
const RECOVERY = 6;
const LONGEST_RECOVERY = 96;
/** A longer gap is a page that was hidden, not a slow one. */
const HIDDEN = 500;

/**
 * Decides from the time between frames how many frames apart a moving card is drawn: every frame
 * while the page keeps up, fewer while it is late.
 */
export class FramePace {
    private apart = 1;
    private last = NaN;
    private total = 0;
    private frames = 0;
    private late = 0;
    private onTime = 0;
    private recovery = RECOVERY;
    /** The reading that led to the last slowing, until it is judged. */
    private before: number | null = null;
    /** What a frame takes however few cards are drawn: a 30 Hz screen, or the page's other work. */
    private floor = 0;

    framesApart(): number { return this.apart; }

    /** Forget the time since the last frame: nothing moved in between. */
    rest(): void { this.last = NaN; }

    frame(now: number): void {
        const gap = now - this.last;
        this.last = now;
        if (!(gap > 0 && gap < HIDDEN)) return;
        this.total += gap;
        if (++this.frames < READING) return;
        const reading = this.total / this.frames;
        this.total = this.frames = 0;
        this.judge(reading);
    }

    private judge(reading: number): void {
        const before = this.before;
        this.before = null;
        if (before !== null && reading > before * 0.95) {
            this.floor = reading;
            this.pace(this.apart - 1);
            return;
        }
        this.late = reading > Math.max(LATE, this.floor * 1.2) ? this.late + 1 : 0;
        this.onTime = reading < ON_TIME ? this.onTime + 1 : 0;
        if (this.onTime) this.floor = 0;
        // Late twice, so the second reading is all of a late page and fit to compare with.
        if (this.late >= 2 && this.apart < SLOWEST) {
            this.pace(this.apart + 1);
            this.before = reading;
        } else if (this.onTime >= this.recovery && this.apart > 1) {
            // Each try waits longer, so a page that can't keep up doesn't go back and forth.
            this.recovery = Math.min(this.recovery * 2, LONGEST_RECOVERY);
            this.pace(this.apart - 1);
        }
    }

    private pace(apart: number): void {
        this.apart = apart;
        this.late = this.onTime = 0;
    }
}

type Draw = (now: number) => void;

const pace = new FramePace();
const waiting = new Map<number, Draw>();
let tick = 0;
let frame: number | null = null;

function onFrame(now: number): void {
    frame = null;
    tick++;
    pace.frame(now);
    const apart = pace.framesApart();
    // Cards take turns, so each frame draws its share of them.
    const due = [...waiting.keys()].filter((turn) => (tick + turn) % apart === 0);
    for (const turn of due) {
        const draw = waiting.get(turn);
        waiting.delete(turn);
        // One card's failure is reported, and stops no other card.
        try { draw?.(now); } catch (error) { setTimeout(() => { throw error; }); }
    }
    if (waiting.size) request();
    else pace.rest();
}

function request(): void { frame ??= requestAnimationFrame(onFrame); }

let turns = 0;
/** A card's place in the turns; keep one for as long as the card lives. */
export function nextTurn(): number { return turns++; }

/** Draw the card with this [turn] on the next frame it is due. */
export function requestPacedFrame(turn: number, draw: Draw): void {
    waiting.set(turn, draw);
    request();
}

export function cancelPacedFrame(turn: number): void { waiting.delete(turn); }
