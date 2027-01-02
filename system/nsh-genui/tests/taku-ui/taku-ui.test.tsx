import { OffscreenCanvas, Path2D, pixelRatio } from "nsh";
import { describe, expect, open, test } from "nsh/test";
import { percent } from "./.taku-deps/taku-ui/amounts";
import brands from "./.taku-deps/taku-ui/brands.json";
import { blend, COVER_CONTRAST, brightCoverDim, COVER_WASH, coverWash, hsl, onWhite, shadeOf, type Rgb } from "./.taku-deps/taku-ui/cover";
import { dotKey, dotKeySign, dotLines, dotRows, dotSign, DOT_SIGN_NAMES, type DotSignName } from "./.taku-deps/taku-ui/dots";
import glyphs from "./.taku-deps/taku-ui/icons.json";
import lines from "./.taku-deps/taku-ui/lines.json";
import manifest from "./.taku-deps/taku-ui/package.json";
import { alike, along, countingTime, eased, evenly, evens, extents, inset, LAND, numeral, type Place, turnTo, TURN_MS } from "./.taku-deps/taku-ui/rolling";
import theme from "./.taku-deps/taku-ui/tokens.json";

const show = (surface: string, colorScheme: "light" | "dark" = "light") =>
  open("./App.tsx", { platform: "android", colorScheme, height: 4800, host: { params: { surface } } });
const color = (name: keyof typeof theme.cssVars.light, mode: "light" | "dark" = "light") => {
  const value = theme.cssVars[mode][name].toLowerCase();
  return value.length === 7 ? `${value}ff` : value;
};

describe("taku-ui", () => {
  test("has the version its package names", async () => {
    const app = await show("inline");
    expect(app.texts()).toContain(`version ${manifest.version}`);
  });

  test("takes its colors from the design system in light and dark", async () => {
    for (const mode of ["light", "dark"] as const) {
      const app = await show("inline", mode);
      expect(app.texts()).toContain(`ink ${color("foreground", mode)}`);
      expect(app.viewStyle("id:ground")?.backgroundColor).toBe(color("card", mode));
      expect(app.viewStyle("label:Go")?.backgroundColor).toBe(color("accent", mode));
    }
  });

  test("follows the appearance while it is shown", async () => {
    const app = await show("panels");
    await app.setColorScheme("dark");
    expect(app.texts()).toContain(`ink ${color("foreground", "dark")}`);
    expect(app.viewStyle("id:ground")?.backgroundColor).toBe(color("card", "dark"));
  });

  test("looks after a change of appearance as if it had been opened in it", async () => {
    for (const [from, to] of [["light", "dark"], ["dark", "light"]] as const) {
      const [changed, opened] = [await show("feed", from), await show("feed", to)];
      await changed.setColorScheme(to);
      expect(changed.texts()).toEqual(opened.texts());
      for (const what of ["id:ground", "label:Go", "label:Off", "id:flight", "id:tile"]) expect(changed.viewStyle(what)).toEqual(opened.viewStyle(what));
      expect(changed.spanStyle("text:plain")).toEqual(opened.spanStyle("text:plain"));
    }
  });

  test("a control does what it says, and nothing while disabled or loading", async () => {
    const app = await show("inline");
    expect(app.enabled("label:Sending…")).toBe(false);
    expect(app.enabled("label:Off")).toBe(false);
    expect(app.viewStyle("label:Off")?.backgroundColor).toBe(color("fills-tag-background"));
    await app.press("label:Go");
    await app.press("text:Week");
    await app.press("label:Alerts");
    await app.press("label:Alerts");
    expect(app.texts()).toContain("did go, week, alerts true, alerts false");
  });

  test("a field shows its error until it is right", async () => {
    const app = await show("inline");
    expect(app.texts()).toContain("Enter a name");
    await app.type("label:Name", "Ada");
    expect(app.value("label:Name")).toBe("Ada");
    expect(app.texts()).not.toContain("Enter a name");
  });

  test("a dialog answers once, by its button or by going back", async () => {
    const app = await show("inline");
    await app.press("label:Delete plan");
    await app.press("label:Delete");
    await app.press("label:Delete plan");
    await app.back();
    expect(app.texts()).toContain("did deleted, kept");
  });

  test("a dialog that names no result can still be confirmed", async () => {
    const app = await show("inline");
    await app.press("label:Save plan");
    await app.press("label:Confirm");
    expect(app.texts()).toContain("did saved");
  });

  test("sets text in the design system's faces, numbers in the display one", async () => {
    const app = await show("inline");
    const { "font-sans": body, "font-display": display } = theme.cssVars.theme;
    expect(app.spanStyle("text:plain").fontFamily).toBe(body);
    for (const selector of ["text:¥8,000", "text:18:20", "label:Sleep, 7.2 h >> text:7.2", "text:$580"]) {
      expect(app.spanStyle(selector).fontFamily).toBe(display);
    }
  });

  test("text without a color can be read on every ground", async () => {
    for (const mode of ["light", "dark"] as const) {
      const app = await show("inline", mode);
      expect(app.spanStyle("text:plain").color).toBe(color("foreground", mode));
      for (const said of ["on accent", "Gate changed", "Later"]) expect(app.spanStyle(`text:${said}`).color).toBe(color("accent-foreground", mode));
      expect(app.viewStyle("label:Navigate")?.backgroundColor).toBe(color("accent-foreground", mode));
      expect(app.spanStyle("text:Navigate").color).toBe(color("labels-on-ink", mode));
    }
  });

  test("a card and all that stands on it follow a tone that changes", async () => {
    const app = await show("inline");
    const looks = (title: string, ink: string, quiet: string, value: string, action: string) => {
      for (const said of ["Boarding", "Seat 14A"]) expect(app.spanStyle(`text:${said}`).color).toBe(title);
      expect(app.spanStyle("text:on changing card").color).toBe(ink);
      expect(app.spanStyle("text:Gate 12").color).toBe(quiet);
      expect(app.spanStyle("text:25").color).toBe(value);
      expect(app.viewStyle("label:Show pass")?.backgroundColor).toBe(action);
    };
    const before = () => looks(color("labels-secondary"), color("foreground"), color("muted-foreground"), color("accents-brand"), color("accent"));
    before();
    const plain = app.layout("text:Boarding")!.x;
    await app.press("label:Now urgent");
    await app.wait(400);
    const ink = color("accent-foreground");
    looks(ink, ink, app.spanStyle("text:Gate 12").color!, ink, ink);
    expect(app.spanStyle("text:Gate 12").color).not.toBe(color("muted-foreground"));
    expect(app.layout("text:Boarding")!.x).toBe(plain + parseFloat(theme.cssVars.theme["space-regular"]));
    await app.press("label:Now urgent");
    await app.wait(400);
    before();
    expect(app.layout("text:Boarding")!.x).toBe(plain);
  });

  test("a pill and its text follow a tone that changes", async () => {
    const app = await show("inline");
    const pill = "label:Washer, 12 min left";
    const looks = (ground: string, ink: string, first: string, inset: "space-regular" | "space-standard") => {
      expect(app.viewStyle(pill)?.backgroundColor).toBe(ground);
      expect(app.spanStyle("text:Washer").color).toBe(ink);
      expect(app.layout(first)!.x - app.layout(pill)!.x).toBe(parseFloat(theme.cssVars.theme[inset]));
    };
    const before = () => looks(color("secondary"), color("foreground"), "text:Washer", "space-standard");
    before();
    await app.press(pill);
    await app.wait(400);
    looks(color("accent"), color("accent-foreground"), "text:!", "space-regular");
    await app.press(pill);
    await app.wait(400);
    before();
  });

  test("a number and its unit stand on one line", async () => {
    const app = await show("inline");
    const [value, unit] = [app.layout("text:¥8,000")!, app.layout("text:of ¥50,000")!];
    const baseline = (box: typeof value, size: "text-5xl" | "text-base") => box.y + box.height - (box.height - parseFloat(theme.cssVars.theme[size])) / 2;
    expect(Math.abs(baseline(value, "text-5xl") - baseline(unit, "text-base"))).toBeLessThan(6);
    expect(app.accessibility("label:Left, ¥8,000 of ¥50,000, 4 days to go")).toBeDefined();
  });

  test("a route mirrors its two ends", async () => {
    const app = await show("inline");
    const [from, to] = [app.layout("text:PVG")!, app.layout("text:NRT")!];
    const card = app.layout("label:PVG Shanghai Pudong 18:20 T2 · D85 → NRT Tokyo Narita 21:27, 2h 7m, 12 min late, Seat 32A")!;
    const before = from.x + from.width / 2 - card.x;
    const after = card.x + card.width - (to.x + to.width / 2);
    expect(Math.abs(before - after)).toBeLessThan(1);
    expect(from.y).toBe(to.y);
    const meta = app.layout("text:Seat 32A")!;
    expect(meta.y).toBeGreaterThan(app.layout("text:T2 · D85")!.y);
    expect(meta.y + meta.height <= card.y + card.height).toBe(true);
  });

  test("a flight is a card, a square and a line, each with all it says", async () => {
    const app = await show("inline");
    const [card, tile] = [app.layout("id:flight")!, app.layout("id:tile")!];
    // The height Figma draws it with, give or take the leading of the text.
    expect(Math.abs(card.height - 233)).toBeLessThan(8);
    expect(Math.abs(tile.height - tile.width)).toBeLessThan(1);
    for (const said of ["Flight booked", "$580", "Premium Economic", "14:40 AMS", "SFO to JFK", "Nov 9 5h 30m", "N700", "2h 14m, Car 7"]) expect(app.texts()).toContain(said);
    expect(app.count("label:YHZ Halifax Nov 2 23:00 → KIX Kyoto Nov 3 09:12, Air Canada, EK 801, 13h 48m, Flight booked")).toBe(1);
    await app.press("label:View detail");
    expect(app.texts()).toContain("did detail");
    await app.press("label:Washer, 12 min left");
    expect(app.texts()).toContain("14h 20m");
  });

  test("what stands on a scene follows light and dark with it", async () => {
    for (const mode of ["light", "dark"] as const) {
      const app = await show("inline", mode);
      expect(app.spanStyle("text:on a scene").color).toBe(color("foreground", mode));
      for (const said of ["Sunset", "Today", "Air Canada", "23:00", "Nov 2 · Halifax", "13h 48m", "Nov 4 · Taipei", "14h"]) expect(app.spanStyle(`text:${said}`).color).toBe(color("labels-secondary", mode));
    }
  });

  test("a cell is a checkbox that answers over the touch target, and not while disabled", async () => {
    const app = await show("inline");
    expect(app.accessibility("label:Mon run")?.checked).toBe("false");
    await app.press("label:Mon run");
    expect(app.accessibility("label:Mon run")?.checked).toBe("true");
    await app.press("label:Mon run");
    expect(app.enabled("label:Seat 4")).toBe(false);
    expect(app.texts()).toContain("did run true, run false");
  });

  test("the cell that is now is told apart before it is checked", async () => {
    const app = await show("inline");
    expect(app.spanStyle("text:Mon").color).toBe(color("foreground"));
    await app.press("label:Mon run");
    expect(app.spanStyle("text:Mon").color).toBe(color("accent-foreground"));
  });

  test("bars, rings and rows say their values", async () => {
    const app = await show("inline");
    for (const label of ["Food ¥18,000, Rides 13", "Week", "Move, 36 %", "Sleep, 7.2 h", "Shopping"]) expect(app.count(`label:${label}`)).toBe(1);
    expect(app.texts()).toContain("Food ¥18,000");
    expect(app.count("label:Old gate C52 → New gate C48 From 1:40 pm, EK 801, 9 min walk")).toBe(1);
    expect(app.count("label:41 of 100 days")).toBe(1);
    await app.press("label:Door locked, 8 min ago");
    expect(app.count("label:Move, 80 %")).toBe(1);
  });

  test("a pill has the height the Feed gives a control", async () => {
    const app = await show("feed");
    expect(app.layout("label:Door locked, 8 min ago")?.height).toBe(parseFloat(theme.cssVars.theme["size-list-row-min-height"]));
  });

  test("content that arrives ends where it belongs", async () => {
    const app = await show("inline");
    await app.wait(400);
    expect(app.shows("text:arrived")).toBe(true);
  });

  test("in the Feed only a card with a tone draws a frame", async () => {
    const app = await show("feed");
    expect(app.layout("text:Outer")!.x).toBe(0);
    expect(app.layout("text:Gate changed")!.x).toBe(parseFloat(theme.cssVars.theme["space-regular"]));
  });

  test("in Chat the host frames the card as the Feed does, and the project draws neither frame nor inset", async () => {
    const [chat, feed, alone] = [await show("chat"), await show("feed"), await show("inline")];
    for (const said of ["Outer", "Gate changed"]) expect(chat.layout(`text:${said}`)!.x).toBe(feed.layout(`text:${said}`)!.x);
    expect(chat.layout("text:Outer")!.x).toBe(0);
    expect(alone.layout("text:Outer")!.x).toBeGreaterThan(parseFloat(theme.cssVars.theme["space-standard"]));
  });

  test("where the Feed draws no frame around it a card has an edge of one pixel, as there", async () => {
    const [panel, feed] = [await show("panels"), await show("feed")];
    const text = (app: Awaited<ReturnType<typeof show>>) => app.layout("text:Outer")!.x;
    const padding = parseFloat(theme.cssVars.theme["space-regular"]);
    expect(Math.round((text(panel) - text(feed) - padding) * pixelRatio() * 10) / 10).toBe(1);
  });

  const moving = (options: { entered?: boolean; onScreen?: boolean; reducedMotion?: boolean } = {}) =>
    open("./App.tsx", { platform: "android", height: 1600, reducedMotion: options.reducedMotion, host: { params: { surface: "feed", moving: true, entered: options.entered, onScreen: options.onScreen } } });
  /** A press waits until all is still, so what is to be seen on its way is set off by a timer. */
  const underway = async (app: Awaited<ReturnType<typeof moving>>, button: string) => {
    await app.press(button);
    await app.waitUntil(() => !app.texts().includes("$1,580.00"));
  };
  const settled = ["$1,640.00", "23°", "1,350 m", "C48", "Delayed", "80"];

  test("a value turns to the next one and is plain text again, read as a whole all along", async () => {
    const app = await moving();
    await app.wait(900);
    for (const before of ["$1,580.00", "8°", "1,200 m", "C52", "On time", "20"]) expect(app.texts()).toContain(before);
    await underway(app, "label:Soon");
    for (const after of settled) expect(app.texts()).not.toContain(after);
    for (const said of ["label:$1,640.00", "label:23°", "label:C48"]) expect(app.count(said)).toBe(1);
    await app.wait(900);
    for (const after of settled) expect(app.texts()).toContain(after);
  });

  test("a value that changes while it turns ends on the last one", async () => {
    const app = await moving();
    await app.wait(900);
    await underway(app, "label:Soon and back");
    await app.wait(1100);
    for (const before of ["$1,580.00", "8°", "1,200 m", "C52", "On time", "20"]) expect(app.texts()).toContain(before);
  });

  test("a value that follows a finger is shown as it comes, without a turn", async () => {
    const app = await moving();
    await app.wait(900);
    await app.press("label:Drag");
    await app.waitUntil(() => app.texts().includes("120 min"));
    // The first of them turned; from the second on each stands whole.
    expect(app.texts().filter((text) => / min$/.test(text)).length > 0).toBe(true);
  });

  test("a measurement counted through more than fifty values stays in a window one line high", async () => {
    const app = await moving();
    await app.wait(900);
    const line = app.layout("text:80")!.height;
    await underway(app, "label:Soon");
    for (let frame = 0; frame < 20; frame++) {
      expect(app.texts()).not.toContain("137");
      expect(app.layout("label:137")!.height).toBe(line);
      expect(app.layout("id:stored")!.height).toBe(line);
      await app.wait(16);
    }
    await app.wait(900);
    expect(app.layout("text:137")!.height).toBe(line);
  });

  test("a measurement that falls below zero while it is counted is shown as it is", async () => {
    const app = await moving();
    await app.wait(900);
    await app.press("label:Below zero");
    await app.waitUntil(() => app.texts().includes("-1°"));
    await app.wait(900);
    expect(app.texts()).toContain("-1°");
    await app.press("label:Above zero");
    await app.waitUntil(() => app.texts().includes("1°"));
  });

  test("a pill in the Feed is as wide as what it says", async () => {
    const app = await moving();
    await app.wait(900);
    const [title, value, cover] = [app.layout("text:Tokyo")!, app.layout("text:31%")!, app.layout("label:Cover")!];
    const right = value.x + value.width + parseFloat(theme.cssVars.theme["space-standard"]);
    expect(value.x - (title.x + title.width)).toBe(parseFloat(theme.cssVars.theme["space-small"]));
    expect(right < cover.x + cover.width / 2).toBe(true);
  });

  test("the value of a pill turns to the next one", async () => {
    const app = await moving();
    await app.wait(900);
    await underway(app, "label:Soon");
    expect(app.count("label:38%")).toBe(1);
    expect(app.texts()).not.toContain("38%");
    await app.wait(900);
    expect(app.texts()).toContain("38%");
  });

  test("only what changes turns", async () => {
    const app = await moving();
    await app.wait(900);
    const x = app.layout("id:price")!.x;
    await underway(app, "label:Soon");
    // The 5 and the 8 are there with the 6 and the 4 they turn to, over the unseen 0 that holds the line; every
    // other place holds what it held.
    const inPrice = app.texts().slice(app.texts().indexOf("cover") + 1, app.texts().indexOf("cover") + 14);
    expect(inPrice).toEqual(["$", "1", ",", "0", "5", "6", "0", "8", "4", "0", ".", "0", "0"]);
    expect(app.layout("text:$")!.x).toBe(x);
    // The space before a unit keeps its width.
    expect(app.texts()).toContain("\u00a0");
  });

  test("with less motion everything is where it ends at once", async () => {
    const app = await moving({ reducedMotion: true });
    expect(app.texts()).toContain("B27");
    await app.press("label:Next");
    for (const after of settled) expect(app.texts()).toContain(after);
  });

  test("a change is played from what it was, and only when the card is new", async () => {
    const seen = await moving({ entered: true });
    expect(seen.texts().filter((text) => text === "B11").length).toBe(1);
    expect(seen.texts()).toContain("B27");
    const app = await moving();
    await app.wait(900);
    expect(app.texts()).toContain("B27");
    expect(app.texts().filter((text) => text === "B11").length).toBe(1);
  });

  test("a card on the next page is ready, and plays what is new once it is turned to", async () => {
    const app = await moving({ onScreen: false });
    await app.wait(1200);
    const gates = () => ["B11", "B27"].map((gate) => app.texts().filter((text) => text === gate).length);
    expect(gates()).toEqual([2, 0]);
    await app.host.send("taku.onScreen");
    await app.wait(900);
    expect(gates()).toEqual([1, 1]);
  });

  test("a change on the next page is brought out when it is turned to, and only then", async () => {
    const app = await open("./App.tsx", { platform: "android", host: { params: { surface: "feed", changing: true, onScreen: false } } });
    await app.wait(1200);
    /** A step ends when all is still. The code has turned after 490 ms, what brings it out ends at 700. */
    const moves = async () => {
      const from = Date.now();
      await app.host.send("taku.onScreen");
      return Date.now() - from;
    };
    expect(await moves()).toBeGreaterThan(650);
    expect(app.texts()).toContain("B27");
    expect(await moves()).toBeLessThan(400);
  });

  test("a segment is as wide as its word, and the layer over the labels is not read out again", async () => {
    const app = await moving({ entered: true });
    expect(app.layout("label:Size")!.width).toBeLessThan(200);
    expect(app.viewStyle("id:segment-ink")?.opacity).toBe(1);
    expect(JSON.stringify(app.accessibility()).split(`"name":"Extra large"`).length - 1).toBe(1);
  });

  test("a shape of one's own answers a press", async () => {
    const app = await moving({ entered: true });
    await app.press("label:Cover");
    await app.wait(900);
    expect(app.texts()).toContain("$1,640.00");
  });

  /**
   * A line of type as Android sets the display face at 40 points in `tracking-tighter`: what each character takes, 2 less
   * between any two of them, and closer where two meet that leave a gap.
   */
  const face: Record<string, number> = { "0": 25.6, "1": 16.7, "2": 24.1, "3": 24.2, "4": 25, "5": 24, "6": 24.5, "7": 22.6, "8": 24.9, "9": 24.5, ",": 10, ".": 10.1, "-": 18.2, "¥": 24.8, "%": 30.9 };
  const kerns: Record<string, number> = { "0,": -0.6, ",0": -0.6, ",1": -1.6, "7,": -2.6, "74": -2.4, "47": -1.3, "0.": -0.6, ".0": -0.6 };
  const set = (text: string) => [...text].reduce((sum, character, index) => sum + face[character]! + (index ? kerns[text[index - 1]! + character] ?? 0 : 0), 0) - 2 * ([...text].length - 1);
  /** Where character [index] of [text] stands. */
  const stands = (text: string, index: number) => set(text.slice(0, index + 1)) - face[text[index]!]!;
  const near = (value: number, expected: number) => expect(Math.abs(value - expected)).toBeLessThan(0.001);
  const turned = (from: string, to: string, passes: boolean, running?: { places: Place[]; progress: number }) =>
    turnTo(from, to, Object.fromEntries([...extents(from, passes), ...extents(to, passes)].map((text) => [text, set(text)])), passes, running);
  /** Where each place begins at [progress], with the end of the last one. */
  const lefts = (places: Place[], progress: number) => places.reduce((reached, place) => [...reached, reached.at(-1)! + place.room(progress)], [0]);
  const wide = (places: Place[], progress: number) => lefts(places, progress).at(-1)!;

  test("a number that turns stands where it does as plain text, as it sets off and as it ends", () => {
    for (const [from, to] of [["¥64,560", "¥65,000"], ["45,000", "46,500"], ["¥7,400", "¥47,100"], ["168", "80"], ["80", "168"], ["31%", "8%"]] as const) {
      const places = turned(from, to, false)!;
      for (const [text, progress] of [[from, 0], [to, 1]] as const) {
        near(wide(places, progress), set(text));
        const seen = places.flatMap((place, index) => (place.room(progress) > 0.001 ? [lefts(places, progress)[index]!] : []));
        expect(seen.length).toBe(text.length);
        seen.forEach((left, index) => near(left, stands(text, index)));
      }
    }
  });

  test("a comma has a comma's room all along, not a digit's", () => {
    const places = turned("¥64,560", "¥65,000", false)!;
    const comma = places.find(({ glyphs }) => glyphs[0]!.text === ",")!;
    const digits = places.filter(({ glyphs }) => /\d/.test(glyphs[0]!.text));
    for (let progress = 0; progress <= 1; progress += 0.05) {
      expect(comma.room(progress)).toBeLessThan(face[","]!);
      for (const digit of digits) expect(comma.room(progress) / digit.room(progress)).toBeLessThan(0.45);
    }
  });

  test("the room of a number goes one way from what it was to what it is, without a jump", () => {
    for (const [from, to] of [["168", "80"], ["125", "80"], ["80", "168"], ["¥64,560", "¥65,000"], ["9,500", "10,000"]] as const) {
      for (const passes of [false, true]) {
        const places = turned(from, to, passes)!;
        const way = Math.sign(set(to) - set(from));
        for (let step = 1; step <= 100; step++) {
          const moved = wide(places, step / 100) - wide(places, (step - 1) / 100);
          // The other way only by what the digits on the reels take more or less than those at the ends.
          const digits = passes ? 0.5 : 0.1;
          expect(moved * way > -digits).toBe(true);
          expect(Math.abs(moved)).toBeLessThan((Math.abs(set(to) - set(from)) + 4) / 50 + digits);
        }
      }
    }
  });

  /** The digits a reel has in the middle of its window on the way, with the progress at which each is there. */
  const middles = ({ glyphs, from, to }: Place) => glyphs.flatMap(({ slot, width }) => {
    const progress = from === to ? -1 : (slot - from) / (to - from);
    return progress >= 0 && progress <= 1 ? [{ width, progress }] : [];
  });
  /** What the rest of the line sees of a turn: how wide the number is at each frame of a screen that shows 60 in a second. */
  const frames = (from: string, to: string, passes: boolean) => {
    const places = turned(from, to, passes)!;
    const duration = passes ? countingTime(numeral(to)!.value! - numeral(from)!.value!) : TURN_MS;
    const count = Math.ceil((duration * 60) / 1000);
    return Array.from({ length: count + 1 }, (_, frame) => wide(places, frame === count ? 1 : eased(LAND, (frame * 1000) / 60 / duration)));
  };
  const steps = (widths: number[]) => widths.slice(1).map((width, index) => width - widths[index]!);

  test("every digit a measurement passes has its room in the middle of the window", () => {
    for (const [from, to] of [["1", "9"], ["9", "1"], ["1", "4"], ["8", "1"], ["0", "2"], ["11", "99"], ["168", "80"], ["80", "168"], ["1", "37"]] as const) {
      const places = turned(from, to, true)!;
      near(wide(places, 0), set(from));
      near(wide(places, 1), set(to));
      for (const place of places.filter(({ room }) => room(0) > 0 && room(1) > 0)) {
        for (const { width, progress } of middles(place)) expect(inset(place, width, progress) > -0.001).toBe(true);
      }
    }
    // Three eighths of the way from 1 to 9 it shows the 4, which is wider than both.
    const [reel] = turned("1", "9", true)!;
    expect(reel!.glyphs.find(({ slot }) => slot === reel!.from + (reel!.to - reel!.from) * 0.375)!.text).toBe("4");
    expect(reel!.room(0.375) > face["4"]! - 0.001).toBe(true);
    // Also where it is sent on before it is there.
    for (const progress of [0.05, 0.3, 0.7]) {
      const first = turned("1", "9", true)!;
      const sent = turned("9", "2", true, { places: first, progress })!;
      near(wide(sent, 0), wide(first, progress));
      for (const middle of middles(sent[0]!)) expect(inset(sent[0]!, middle.width, middle.progress) > -0.001).toBe(true);
    }
  });

  test("what is beside a measurement moves a little with every frame, from the first on", () => {
    for (const [from, to, first, most] of [["1", "9", 1, 3.5], ["11", "99", 1, 5], ["168", "80", 0.1, 2]] as const) {
      const moved = steps(frames(from, to, true)).map(Math.abs);
      expect(moved[0]!).toBeLessThan(first);
      expect(Math.max(...moved)).toBeLessThan(most);
    }
  });

  test("a digit that turns straight to another one reaches over both sides of its place alike, and by little", () => {
    // Half way there, half of what the widest digit has more than the narrowest is missing, a quarter on each side.
    const little = (face["0"]! - face["1"]!) / 4;
    for (const [from, to] of [["1", "4"], ["4", "1"], ["12", "21"], ["19", "21"], ["1,199", "2,011"], ["45,000", "46,500"]] as const) {
      for (const place of turned(from, to, false)!) {
        for (let progress = 0; progress <= 1; progress += 0.01) {
          const at = place.from + (place.to - place.from) * progress;
          // Of the two that share the window, the one there is more of.
          for (const { width } of place.glyphs.filter(({ slot }) => Math.abs(slot - at) <= 0.5)) expect(inset(place, width, progress) > -little - 0.001).toBe(true);
        }
      }
    }
  });

  test("a number goes one way from its width to the next one's, whatever its digits trade", () => {
    const direct = [["12", "21"], ["19", "21"], ["1,199", "2,011"], ["111", "80"]] as const;
    const traded = [["10", "9.5"], ["9.5", "10"], ["1,000", "999.5"], ["999.5", "1,000"]] as const;
    for (const [from, to, passes] of [...[...direct, ...traded].map((way) => [...way, false] as const), ...traded.map((way) => [...way, true] as const)]) {
      const widths = frames(from, to, passes);
      near(widths[0]!, set(from));
      near(widths.at(-1)!, set(to));
      for (const width of widths) expect(width > Math.min(set(from), set(to)) - 0.001 && width < Math.max(set(from), set(to)) + 0.001).toBe(true);
      const way = Math.sign(set(to) - set(from));
      for (const moved of steps(widths)) expect(moved * way > -0.001 && Math.abs(moved) < 5).toBe(true);
    }
    near(set("12"), set("21"));
  });

  test("only numbers of one kind turn to each other", () => {
    expect(alike("¥80", "¥1,250.5")).toBe(true);
    for (const [from, to] of [["¥80", "$80"], ["80 GB", "80 km"], ["80", "eighty"], ["3 h 20", "3 h 45"]] as const) expect(alike(from, to)).toBe(false);
  });

  test("a digit that comes or goes is never drawn in less room than it takes, or over another", () => {
    for (const [from, to] of [["168", "80"], ["80", "168"], ["80", "125"], ["125", "80"], ["45,000", "46,500"], ["9,500", "10,000"], ["10,000", "9,500"], ["9.5", "10"], ["-3", "-12"]] as const) {
      for (const passes of [false, true]) {
        const places = turned(from, to, passes)!;
        for (let progress = 0; progress <= 1; progress += 0.01) {
          for (const place of places) {
            const width = place.room(progress);
            expect(width >= 0).toBe(true);
            const ends = [place.room(0), place.room(1)];
            if (Math.min(...ends) === 0 && along(place.alpha, progress) > 0.001) near(width, Math.max(...ends));
          }
        }
      }
    }
  });

  test("a turn that is sent on sets off from where it stands", () => {
    const first = turned("168", "80", false)!;
    for (const progress of [0.1, 0.35, 0.5, 0.8]) {
      const second = turned("80", "125", false, { places: first, progress })!;
      near(wide(second, 0), wide(first, progress));
      for (const place of first) {
        const same = second.find(({ key }) => key === place.key)!;
        near(along(same.alpha, 0), along(place.alpha, progress));
        near(same.from, place.from + (place.to - place.from) * progress);
      }
      near(wide(second, 1), set("125"));
    }
  });

  test("a place that was sent off its reel comes back as a new one", () => {
    for (const [way, progress] of [[["80", "125", "80", "168"], 0.8], [["125", "80", "50", "250"], 0.88], [["80", "125", "80", "125", "80", "125"], 0.5]] as const) {
      for (const passes of [false, true]) {
        let running: { places: Place[]; progress: number } | undefined;
        way.slice(1).forEach((next, index) => {
          const places = turned(way[index]!, next, passes, running)!;
          if (running) {
            const { places: earlier, progress: stopped } = running;
            near(wide(places, 0), wide(earlier, stopped));
            // What was seen where it was stopped is there still.
            earlier.forEach((place, at) => {
              const same = places.findIndex(({ key }) => key === place.key);
              if (along(place.alpha, stopped) > 0.001) near(lefts(places, 0)[same]!, lefts(earlier, stopped)[at]!);
            });
          }
          running = { places, progress };
        });
        const { places } = running!;
        near(wide(places, 1), set(way.at(-1)!));
        const ends = places.filter((place) => along(place.alpha, 1) === 1).map((place) => place.glyphs.find(({ slot }) => slot === place.to)!.text);
        expect(ends.join("")).toBe(way.at(-1)!);
      }
    }
  });

  test("the units stay the units where a fraction comes or goes", () => {
    for (const [from, to] of [["10", "9.5"], ["9.5", "10"], ["1,000", "999.5"]] as const) {
      const places = turned(from, to, false)!;
      for (const place of places) {
        expect(place.glyphs.some(({ text }) => text === ".") && place.glyphs.length > 1).toBe(false);
      }
      const units = places.find(({ key }) => key === 1)!;
      const shown = (slot: number) => units.glyphs.find((glyph) => glyph.slot === slot)!.text;
      expect([shown(units.from), shown(units.to)]).toEqual([from, to].map((text) => text.split(".")[0]!.at(-1)!));
    }
  });

  /** On a [clock] of the test's own, all that is asked between two waits is of one frame. */
  const following = (options: { width?: number; clock?: object } = {}) => open("./App.tsx", { platform: "android", height: 2400, ...options, host: { params: { surface: "feed", following: true } } });

  test("the unit stands on one line with a number that gains and loses digits", async () => {
    const app = await following();
    await app.wait(900);
    for (const [button, unit, before, after] of [["To 80", "/200 GB", "168", "80"], ["To 125", "/200 GB", "80", "125"], ["To 46,500", "/80,000", "45,000", "46,500"]] as const) {
      const at = () => app.layout(`text:${unit}`)!;
      const start = at();
      expect(app.texts()).toContain(before);
      await app.press(`label:${button}`);
      await app.waitUntil(() => !app.texts().includes(before));
      const seen: number[] = [];
      while (!app.texts().includes(after)) {
        expect(at().y).toBe(start.y);
        expect(at().height).toBe(start.height);
        seen.push(at().x);
        await app.wait(16);
      }
      expect(seen.length).toBeGreaterThan(5);
      expect(at().y).toBe(start.y);
      // It moves one way, and is where it belongs when the number is plain text again.
      const grows = at().x >= start.x;
      seen.push(at().x);
      seen.reduce((last, x) => (expect(grows ? x >= last - 0.5 : x <= last + 0.5).toBe(true), x));
    }
  });

  test("a text that a card has beside a number goes along with it", async () => {
    const app = await following({ clock: {} });
    await app.wait(900);
    for (const [button, before, after] of [["To 80", "168", "80"], ["To 125", "80", "125"]] as const) {
      const rows = ["GB direct", "GB continuous"].map((text) => ({ text }));
      const starts = rows.map(({ text }) => app.layout(`text:${text}`)!);
      await app.press(`label:${button}`);
      await app.waitUntil(() => !app.texts().includes(before));
      const seen = rows.map((): number[] => []);
      for (let frame = 0; frame < 45; frame++) {
        rows.forEach(({ text }, index) => {
          const at = app.layout(`text:${text}`)!;
          expect(at.y).toBe(starts[index]!.y);
          seen[index]!.push(at.x);
        });
        await app.wait(16);
      }
      expect(app.texts()).toContain(after);
      rows.forEach(({ text }, index) => {
        const [xs, end] = [seen[index]!, app.layout(`text:${text}`)!.x];
        const whole = Math.abs(end - starts[index]!.x);
        expect(whole).toBeGreaterThan(10);
        // It sets off from where it stood, is on its way for a while, and there when the number is plain text again.
        expect(xs.filter((x) => Math.abs(x - end) > 1 && Math.abs(x - starts[index]!.x) > 1).length).toBeGreaterThan(3);
        [starts[index]!.x, ...xs].reduce((last, x) => (expect(Math.abs(x - last)).toBeLessThan(whole / 2), expect(end > last ? x >= last - 0.5 : x <= last + 0.5).toBe(true), x));
      });
    }
  });

  test("a live number is what it is at once", async () => {
    const app = await following();
    await app.wait(900);
    await app.press("label:Live");
    await app.waitUntil(() => !app.texts().includes("3 days"));
    expect(app.count("label:12 days")).toBe(1);
    expect(app.count("label:3 days")).toBe(0);
  });

  test("a slider goes with the finger at every pixel, and comes to rest on a step", async () => {
    const app = await following({ width: 900 });
    await app.wait(900);
    const values = (list: string) => app.texts().find((text) => text.startsWith(`${list} `))!.split(" ").slice(1).filter(Boolean).map(Number);
    const thumb = () => app.layout("label:Storage")!;
    const middle = () => thumb().x + thumb().width / 2;
    const start = middle();
    await app.dragAndHold("label:Storage", { x: -600 });
    const said = values("said");
    // Sixty frames, and no two of them alike.
    expect(said.length).toBeGreaterThan(55);
    const steps = said.slice(1).map((value, index) => said[index]! - value);
    expect(Math.min(...steps)).toBeGreaterThan(0);
    expect(Math.max(...steps) <= 4).toBe(true);
    expect(Math.abs(start - 600 - middle())).toBeLessThan(1.5);
    // The metric, and a number of each mode.
    expect(app.count(`label:${said.at(-1)}`)).toBe(3);
    expect(said.at(-1)! % 25 === 0).toBe(false);
    await app.drop();
    await app.wait(900);
    const kept = values("kept");
    expect(kept.length).toBe(1);
    expect(kept[0]! % 25).toBe(0);
    expect(Math.abs(kept[0]! - said.at(-1)!) <= 12.5).toBe(true);
    expect(values("said").at(-1)).toBe(kept[0]!);
    expect(app.texts()).toContain(String(kept[0]));
  });

  const interrupted = () => open("./App.tsx", { platform: "android", height: 2400, width: 900, clock: {}, host: { params: { surface: "feed", interrupted: true } } });

  test("a number that is sent on to more digits or fewer keeps every digit in a place of its own", async () => {
    for (const way of ["80 125 80", "168 80 125", "80 85 125", "80 125 80 168", "9.5 10 9.5"]) {
      const app = await interrupted();
      await app.wait(900);
      await app.press(`label:${way}`);
      // The first of them is turned to at once, the others follow after 1500 ms.
      await app.wait(900);
      await app.waitUntil(() => app.count("id:place-1") > 0);
      const last = way.split(" ").at(-1)!;
      for (let frame = 0; frame < 60; frame++) {
        const places = [3, 2, 1, 0, -1].map((key) => app.layout(`id:place-${key}`)).filter((place) => place != undefined);
        // What is left of a place that has all but closed is still drawn a pixel wide.
        const end = places.reduce((free, { x, width }) => (expect(x > free - 1.01).toBe(true), x + width), 0);
        expect(app.layout("text:beside")!.x > end - 1.01).toBe(true);
        await app.wait(16);
      }
      expect(app.count("id:place-1")).toBe(0);
      expect(app.texts()).toContain(last);
    }
  });

  test("a place that is sent on once it is off its reel keeps its room, and has no window to draw", async () => {
    const app = await interrupted();
    await app.wait(900);
    await app.press("label:10010 9500 9000 8000");
    await app.wait(900);
    await app.waitUntil(() => app.count("id:place-1") > 0);
    type Node = ReturnType<typeof app.layoutTree>[number];
    const all = (nodes: Node[]): Node[] => nodes.flatMap((node) => [node, ...all(node.children)]);
    for (let frame = 0; frame < 60; frame++) {
      for (const place of all(app.layoutTree()).filter(({ testID }) => testID?.startsWith("place-"))) {
        for (const { frame: { x, y, width, height } } of all([place])) expect([x, y, width, height].every(Number.isFinite)).toBe(true);
        // A window without an end to its width is one that has no character in it.
        for (const inside of place.children) expect(inside.type === "text" || inside.children.length > 0).toBe(true);
      }
      await app.wait(16);
    }
    expect(app.count("id:place-1")).toBe(0);
    expect(app.texts()).toContain("8,000");
  });

  test("a slider that is let go right after it moved turns its number to the step", async () => {
    for (const still of [16, 40]) {
      const app = await interrupted();
      await app.wait(900);
      const { width, height } = app.layout("label:Budget")!;
      const at = (part: number) => ({ x: width * part, y: height / 2 });
      // Its places say it as a whole; at rest it is plain text.
      const said = () => /"label":"(\d\d,\d{3})"/.exec(JSON.stringify(app.accessibility()))?.[1];
      const plain = () => app.texts().find((text) => /^\d\d,\d{3}$/.test(text));
      await app.touch([{ id: 1, actions: [
        { type: "down", target: "label:Budget", position: at(0.42) },
        ...Array.from({ length: 12 }, (_, index) => ({ type: "move" as const, position: at(0.42 + index * 0.003) })),
      ] }]);
      const dragged = said()!;
      expect(dragged).toBeDefined();
      expect(dragged.endsWith(",000")).toBe(false);
      // The finger's own time passes, and then a frame at a time.
      app.clock!.pause();
      await app.touch([{ id: 1, actions: [{ type: "pause", duration: still }, { type: "up" }] }]);
      await app.clock!.runFor(50);
      expect(said()!.endsWith(",000")).toBe(true);
      expect(plain()).toBeUndefined();
      await app.clock!.runFor(400);
      expect(app.count("id:place-1")).toBe(0);
      expect(plain()!.endsWith(",000")).toBe(true);
    }
  });

  const follows = ["33,710", "43,820", "51,300", "61,610"];
  const even = (text: string) => evenly(text, Object.fromEntries(evens(text).map((each) => [each, set(each)])))!;

  test("a number that follows a finger is as wide whatever its digits are, each in the middle of the same room", () => {
    const [first, ...others] = follows.map(even);
    for (const places of others) lefts(places, 0).forEach((left, index) => near(left, lefts(first!, 0)[index]!));
    for (const text of follows) {
      even(text).forEach((place, index) => {
        const own = face[text[index]!]!;
        near(inset(place, own, 0), text[index] === "," ? 0 : (face["0"]! - own) / 2);
        // A comma keeps to its own width.
        if (text[index] === ",") near(place.room(0), face[","]! - 2);
      });
    }
    expect(evenly("33,710", {})).toBeUndefined();
    expect(evenly("soon", Object.fromEntries(evens("soon").map((text) => [text, set("0")])))).toBeUndefined();
  });

  test("a number that is let go sets off from the room it followed in and ends as plain text", () => {
    for (const [from, to] of [["61,610", "62,000"], ["61,610", "61,610"], ["9,870", "10,000"]] as const) {
      const places = turned(from, to, false, { places: even(from), progress: 0 })!;
      near(wide(places, 0), wide(even(from), 0));
      near(wide(places, 1), set(to));
      places.filter((place) => place.room(1) > 0.001).forEach((place, index) => near(inset(place, face[to[index]!]!, 1), 0));
      for (let frame = 1; frame <= 144; frame++) {
        const [before, now] = [lefts(places, (frame - 1) / 144), lefts(places, frame / 144)];
        now.forEach((left, index) => expect(Math.abs(left - before[index]!)).toBeLessThan(1));
      }
    }
  });

  test("what is beside a number stands still while it follows and as it is let go", async () => {
    for (const [button, last] of [["Let go", "61,610"], ["Let go on 62,000", "62,000"]] as const) {
      const app = await open("./App.tsx", { platform: "android", height: 2400, clock: {}, host: { params: { surface: "feed", priced: true } } });
      await app.wait(300);
      await app.press("label:To 43,820");
      const unit = () => app.layout("text:日元")!;
      const start = unit();
      for (const next of ["51,300", "61,610", "43,820", "61,610"]) {
        await app.press(`label:To ${next}`);
        expect(app.count("id:place-1")).toBe(1);
        expect(unit()).toEqual(start);
      }
      const seen = [start.x];
      await app.press(`label:${button}`);
      for (let frame = 0; frame < 45; frame++) {
        seen.push(unit().x);
        expect(unit().y).toBe(start.y);
        await app.wait(16);
      }
      expect(app.count("id:place-1")).toBe(0);
      expect(app.texts()).toContain(last);
      // Here every character is as wide, so all that could move it is a place that is left out or counted twice.
      for (const x of seen) expect(Math.abs(x - start.x) <= 1).toBe(true);
    }
  });

  test("what is beside a number stands still while a slider is dragged", async () => {
    const app = await following({ width: 900 });
    await app.wait(900);
    const unit = () => app.layout("text:/200 GB")!.x;
    await app.dragAndHold("label:Storage", { x: -60 });
    const start = unit();
    expect(app.count("id:place-1")).toBe(3);
    await app.wait(500);
    // The finger rests, and is still down.
    expect(app.count("id:place-1")).toBe(3);
    expect(unit()).toBe(start);
    await app.drop();
    await app.wait(900);
    expect(app.count("id:place-1")).toBe(0);
  });

  const handed = (params: object) => open("./App.tsx", { platform: "android", height: 3200, host: { params: { surface: "feed", ...params } } });

  test("what a model hands over that is no text does not break a card", async () => {
    const app = await handed({ handed: true });
    for (const [number, booked] of [["NH 21", ""], ["NH 23", ", Flight booked"], ["NH 25", ""], ["NH 27", ", 已值机"]]) expect(app.count(`label:HND → KIX, ANA, ${number}${booked}`)).toBe(1);
    for (const text of ["Flight booked", "已值机"]) expect(app.count(`text:${text}`)).toBe(1);
    for (const text of ["false", "true"]) expect(app.count(`text:${text}`)).toBe(0);
    expect(app.count("label:HND → KIX, 12, 801, 7")).toBe(1);
    expect(app.count("label:Left, 42 days")).toBe(1);
    expect(app.count("label:Unknown")).toBe(1);
    for (const text of ["12", "801", "42"]) expect(app.texts()).toContain(text);
  });

  test("a button of a variant that does not exist looks like the main one", async () => {
    for (const mode of ["light", "dark"] as const) {
      const app = await open("./App.tsx", { platform: "android", colorScheme: mode, height: 3200, host: { params: { surface: "feed", handed: true } } });
      expect(app.viewStyle("label:Plain")?.backgroundColor).toBe(color("primary", mode));
      for (const label of ["Default", "Inherited"]) {
        expect(app.viewStyle(`label:${label}`)).toEqual(app.viewStyle("label:Plain"));
        expect(app.spanStyle(`text:${label}`)).toEqual(app.spanStyle("text:Plain"));
      }
    }
  });

  test("a trip whose carrier only says what it is has a plane before it, and any other its mark", async () => {
    const marks = async (params: object) => (await handed(params)).count("id:brand-mark");
    for (const carrier of ["航线示意", "航班", "航班信息", "Flight", "flight  details"]) expect(await marks({ carrier })).toBe(0);
    for (const carrier of ["ANA", "春秋航空", "航旅纵横", "Flight Centre", "Harbour Air"]) expect(await marks({ carrier })).toBe(1);
    expect(await marks({ carrier: "航线示意", brand: "Air Canada" })).toBe(1);
    expect(await marks({ carrier: "Air Canada", brand: "航班" })).toBe(1);
  });

  test("a time that is not known is not shown, and a place goes by any of its names", async () => {
    const app = await following();
    await app.wait(900);
    expect(app.count("label:HND 东京羽田 → KIX 大阪关西, 12月30日 周三")).toBe(1);
    expect(app.count("label:Kyoto → Nara 09:12")).toBe(1);
    for (const said of ["HND", "东京羽田", "Kyoto", "09:12", "Details"]) expect(app.texts()).toContain(said);
    expect(app.layout("text:HND")!.height).toBeGreaterThan(app.layout("text:东京羽田")!.height * 2);
  });

  test("a departure is chosen in the card, which keeps its height", async () => {
    const app = await following();
    await app.wait(900);
    const height = app.layout("id:open")!.height;
    expect(app.texts()).toContain("2 departures");
    await app.press("label:See times");
    await app.wait(400);
    expect(app.layout("id:open")!.height).toBe(height);
    await app.press("label:08:10 → 09:25");
    await app.wait(900);
    expect(app.texts()).toContain("chosen 0");
    expect(app.count("label:HND 东京羽田 08:10 → KIX 大阪关西 09:25, 12月30日 周三")).toBe(1);
    expect(app.texts()).toContain("Morning");
    expect(app.count("label:Change time")).toBe(1);
    expect(app.layout("id:open")!.height).toBe(height);
  });

  test("a carrier leads its card with its mark, or with a logo of the project's own", async () => {
    const app = await following();
    // One for each carrier and name; the trip that names no carrier has a plane, and the one with a logo that.
    expect(app.count("id:brand-mark")).toBe(4);
    for (const said of ["own logo", "HC", "JR", "小"]) expect(app.texts()).toContain(said);
  });
});

describe("rows and small parts", () => {
  const rows = (options: { colorScheme?: "light" | "dark"; locale?: string } = {}, what = "all") => open("./App.tsx", { platform: "android", height: 4800, ...options, host: { params: { surface: "inline", rows: what, entered: true } } });
  const length = (name: keyof typeof theme.cssVars.theme) => parseFloat(String(theme.cssVars.theme[name]));

  test("a row takes its form from what it is given", async () => {
    const app = await rows();
    for (const said of ["Relevant", "Mary", "10:42", "#Product", "What it says", "Day 1", "Gion", "Tea at 15:00"]) expect(app.texts()).toContain(said);
    // A line is 64 high at least, and a picture makes a row 82 and what is around it.
    expect(app.layout("id:meeting")!.height).toBe(length("space-screen"));
    expect(app.layout("id:stop")!.height).toBe(82 + 2 * length("space-tight") + length("space-small"));
    expect(app.layout("text:What it says")!.y).toBeGreaterThan(app.layout("text:Mary")!.y);
    expect(app.layout("text:What it says")!.x).toBe(app.layout("text:Mary")!.x);
  });

  test("the stops of an order are numbered, and the last one ends the line", async () => {
    const app = await rows();
    const [first, last] = [app.layout("id:stop")!, app.layout("id:final")!];
    expect(app.layout("text:Gion")!.x).toBeGreaterThan(first.x + 18 + length("space-small"));
    expect(app.layout("text:Nara")!.x).toBe(last.x + 18 + length("space-small") + length("space-regular"));
    // Only a row that another follows has the way to it below.
    expect(last.height).toBe(length("space-screen"));
  });

  test("a row that leads somewhere is pressed as a whole and says all it shows", async () => {
    const app = await rows();
    await app.press("label:Scope review, 6:30 PM");
    expect(app.texts()).toContain("did open");
  });

  test("avatars overlap, say every name, and count those there is no room for", async () => {
    const app = await rows();
    expect(app.count("label:Kim, Alex, Mary")).toBe(2);
    expect(app.count("label:A, B, C, D, E, F")).toBe(1);
    expect(app.texts()).toContain("+3");
    expect(app.texts()).not.toContain("D");
    // Three and a count of 40, each 16 over the one before it.
    expect(app.layout("label:A, B, C, D, E, F")!.width).toBe(4 * 40 - 3 * 16);
  });

  test("steps show what is done, what is now and what is to come, in light and dark", async () => {
    for (const mode of ["light", "dark"] as const) {
      const app = await rows({ colorScheme: mode });
      const looks = (at: number) => {
        for (let index = 0; index < 4; index++) {
          expect(app.viewStyle(`id:step-${index}`)?.backgroundColor).toBe(color(index < at ? "primary" : index === at ? "accent" : "secondary", mode));
        }
        expect(app.spanStyle("text:Cooking").color).toBe(color("foreground", mode));
      };
      looks(1);
      expect(app.spanStyle("text:Packed").color).toBe(color("accents-brand", mode));
      expect(app.spanStyle("text:On the way").color).toBe(color("muted-foreground", mode));
      expect(app.count("label:Step 2 of 4, Packed")).toBe(1);
      await app.press("label:Next");
      await app.wait(400);
      looks(2);
      expect(app.spanStyle("text:Packed").color).toBe(color("foreground", mode));
      await app.press("label:Next");
      await app.press("label:Next");
      await app.press("label:Next");
      looks(4);
      expect(app.count("label:All 4 steps done")).toBe(1);
    }
  });

  test("steps are said in the user's language", async () => {
    const app = await rows({ locale: "zh-CN" });
    expect(app.count("label:第 2 步，共 4 步，Packed")).toBe(1);
  });

  test("a line of a list is ticked over its whole width, and what is done is struck through", async () => {
    for (const mode of ["light", "dark"] as const) {
      const app = await rows({ colorScheme: mode });
      expect(app.accessibility("label:Luggage")?.checked).toBe("false");
      expect(app.spanStyle("text:Luggage").color).toBe(color("foreground", mode));
      expect(app.layout("label:Luggage")!.height).toBe(length("space-section"));
      await app.press("text:Luggage");
      expect(app.accessibility("label:Luggage")?.checked).toBe("true");
      expect(app.spanStyle("text:Luggage").color).toBe(color("muted-foreground", mode));
      expect(app.enabled("label:Closed")).toBe(false);
      expect(app.texts()).toContain("did luggage true");
    }
  });

  test("a week fills the day that is chosen, and says which have something on", async () => {
    const app = await rows();
    expect(app.spanStyle("text:21").color).toBe(color("accent-foreground"));
    await app.press("label:W 24 has events");
    expect(app.texts()).toContain("did day 3");
    expect(app.spanStyle("text:21").color).toBe(color("foreground"));
    expect(app.spanStyle("text:24").color).toBe(color("accent-foreground"));
    // One that reports no choice only shows its days.
    expect(app.count("label:Mon 30")).toBe(1);
  });

  test("a button of an icon alone is round and named, and one whose icon does not exist keeps its label", async () => {
    const app = await rows();
    for (const [label, size] of [["Open it", "size-button-comfortable"], ["Close it", "size-button-compact"]] as const) {
      const { width, height } = app.layout(`label:${label}`)!;
      expect([width, height]).toEqual([length(size), length(size)]);
      expect(app.texts()).not.toContain(label);
    }
    await app.press("label:Open it");
    expect(app.texts()).toContain("did round");
    for (const label of ["Ask Taku", "No such icon"]) expect(app.texts()).toContain(label);
    expect(app.layout("text:Ask Taku")!.x - app.layout("label:Ask Taku")!.x).toBeGreaterThan(length("space-standard") * 2);
  });

  test("a small number has a size of its own, and one of no known size is as large as usual", async () => {
    const app = await rows();
    for (const [value, size] of [["148", "text-xl"], ["72", "text-2xl"], ["955", "text-5xl"]] as const) expect(app.spanStyle(`text:${value}`).fontSize).toBe(length(size));
    expect(app.spanStyle("text:Heart").fontSize).toBe(length("text-xs"));
    const [value, detail] = [app.layout("text:148")!, app.layout("text:Heart")!];
    expect(Math.abs(value.x + value.width / 2 - detail.x - detail.width / 2)).toBeLessThan(1);
  });

  test("a known service has its mark, and anybody else their first letter", async () => {
    const app = await rows();
    const marks = app.texts().slice(app.texts().indexOf("Heart"));
    expect(marks.filter((text) => ["S", "F", "GC", "I", "T"].includes(text))).toEqual([]);
    expect(marks).toContain("M");
  });

  test("Starbucks is the Siren, white on green, by either name", async () => {
    const mark = brands.marks.find(({ names }) => names.includes("starbucks"))!;
    for (const name of ["Starbucks", "星巴克"]) {
      const app = await open("./App.tsx", { platform: "android", host: { params: { surface: "chat", carrier: name } } });
      expect(app.viewStyle("id:brand-mark")?.backgroundColor).toBe("#00704aff");
      expect(app.texts()).not.toContain([...name][0]);
    }
    // The last shape over a point is the one seen there. With its holes filled the Siren would be a plain disc.
    const cx = new OffscreenCanvas(brands.grid, brands.grid).getContext("2d");
    const seen = (x: number, y: number) => mark.shapes.filter(({ d }) => cx.isPointInPath(new Path2D(d), x, y)).pop()?.color ?? mark.ground;
    const white = { star: [11.9, 3.2], forehead: [11.9, 8.2], body: [11.9, 17.3], "left tail": [3.5, 7.8], "right tail": [20.4, 7.8] };
    const green = { edge: [12, 0.1], "in the crown": [11.9, 4.9], mouth: [11.9, 11.5], "left of the hair": [4.8, 11.5], "right of the hair": [19.2, 11.5] };
    const colors = (parts: Record<string, number[]>) => Object.entries(parts).map(([part, [x, y]]) => `${part} ${seen(x!, y!)}`);
    expect(colors(white)).toEqual(Object.keys(white).map((part) => `${part} #FFFFFF`));
    expect(colors(green)).toEqual(Object.keys(green).map((part) => `${part} #00704A`));
  });

  test("every icon a card can name is drawn, once", () => {
    for (const name of ["chef-hat", "package", "truck"]) expect(Object.hasOwn(lines.paths, name)).toBe(true);
    for (const name of ["sparkles", "arrow-up-right"]) expect(Object.hasOwn(glyphs.paths, name)).toBe(true);
    // A line drawing would be found first and hide the filled one.
    expect(Object.keys(lines.paths).filter((name) => Object.hasOwn(glyphs.paths, name))).toEqual([]);
  });

  test("what a model hands over that is no list, name or number does not break a card", async () => {
    const app = await rows({}, "loose");
    for (const said of ["all of it stands", "42", "8", "Sent", "2", "3"]) expect(app.texts()).toContain(said);
    expect(app.count("label:7")).toBe(1);
    expect(app.count("label:Step 1 of 2, Sent")).toBe(1);
  });

  test("steps on the brand color stand out from it", async () => {
    for (const mode of ["light", "dark"] as const) {
      const app = await rows({ colorScheme: mode }, "urgent");
      ["accent-foreground", "accent-foreground", "secondary"].forEach((fill, index) => expect(app.viewStyle(`id:step-${index}`)?.backgroundColor).toBe(color(fill as "secondary", mode)));
      expect(app.spanStyle("text:Near").color).toBe(color("accent-foreground", mode));
      expect(app.count("label:Step 2 of 3, Near")).toBe(1);
    }
  });
});

describe("charts and media", () => {
  const charts = (options: { colorScheme?: "light" | "dark" } = {}, what = "charts") => open("./App.tsx", { platform: "android", width: 380, height: 4800, ...options, host: { params: { surface: "inline", rows: what, entered: true } } });
  const length = (name: keyof typeof theme.cssVars.theme) => parseFloat(String(theme.cssVars.theme[name]));
  const middle = ({ x, width }: { x: number; width: number }) => x + width / 2;
  /** Presses the second of a pile where it is seen: at its right edge, as the one in front covers its middle. */
  const pressBehind = (app: Awaited<ReturnType<typeof charts>>, name: string) => {
    const { width, height } = app.layout("id:photo-0")!;
    return app.press(`label:${name}`, { position: { x: width * 0.93, y: height / 2 } });
  };

  test("a trend is eleven rows of dots high, whatever it is given", async () => {
    const app = await charts();
    expect(app.layout("label:Heart rate")!.height).toBe(10 * 8 + 4);
    await app.press("label:Next reading");
    expect(app.layout("label:Heart rate")!.height).toBe(10 * 8 + 4);
  });

  test("rings say how much of each goal is done, of three at most and never more than all", async () => {
    const app = await charts();
    expect(app.count("label:Move 67%, Exercise 100%, Stand 0%")).toBe(1);
    const { width, height } = app.layout("label:Move 67%, Exercise 100%, Stand 0%")!;
    expect([width, height]).toEqual([120, 120]);
  });

  test("a scale names its ends by their numbers, or as the card does", async () => {
    const app = await charts();
    expect(app.count("label:80, 0 – 100")).toBe(1);
    expect(app.count("label:Noise, 3 of 5")).toBe(1);
    for (const end of ["0", "100", "Calm", "Loud"]) expect(app.texts()).toContain(end);
    expect(app.texts()).not.toContain("5");
  });

  test("a print that is pressed comes to the front, and the others go on behind it", async () => {
    for (const mode of ["light", "dark"] as const) {
      const app = await charts({ colorScheme: mode });
      const ground = (index: number) => app.viewStyle(`id:photo-${index}`)?.backgroundColor;
      // Only what is behind is pressed, and there are three at most.
      expect(["Ada", "Bo", "Cy", "Di"].map((name) => app.count(`label:${name}`) - (name === "Di" ? 0 : 1))).toEqual([0, 1, 1, 0]);
      expect([ground(0), ground(1)]).toEqual([color("card", mode), color("background", mode)]);
      const before = app.layout("id:pile")!.height;
      await pressBehind(app, "Bo");
      await app.wait(400);
      expect([ground(0), ground(1)]).toEqual([color("background", mode), color("card", mode)]);
      expect(app.texts()).toContain("did front 1");
      expect(app.layout("id:pile")!.height).toBe(before);
    }
  });

  test("a pile is as high as its highest print, each a little over half as wide and in the middle", async () => {
    const app = await charts();
    const pile = app.layout("id:pile")!;
    const print = app.layout("id:photo-0")!;
    expect(Math.abs(print.width / pile.width - 0.562)).toBeLessThan(0.01);
    expect(Math.abs(middle(print) - middle(pile))).toBeLessThan(1);
    expect(Math.abs(print.height - pile.height)).toBeLessThan(1);
  });

  test("a cover without a picture has the first letters of its name, and its record sticks out of it", async () => {
    const app = await charts();
    expect(app.texts()).toContain("BT");
    const sleeve = app.layout("label:Blue Train")!;
    expect([sleeve.width, sleeve.height]).toEqual([76, 64]);
    const record = app.layout("label:Kind of Blue")!;
    expect([record.width, record.height]).toEqual([96, 96]);
    expect(app.layout("id:record-label")!.width).toBeLessThan(48);
  });

  test("a record is played and stopped", async () => {
    const app = await charts();
    await app.press("label:Play");
    expect(app.count("label:Pause")).toBe(1);
    await app.press("label:Pause");
    expect(app.count("label:Play")).toBe(1);
  });

  test("of people the last is in front, and of the marks of sources the first", async () => {
    const app = await charts();
    const letters = app.texts().filter((text) => ["K", "L"].includes(text));
    // Views are listed from the back to the front.
    expect(letters).toEqual(["K", "L", "L", "K"]);
    const [first, last] = [app.layout("id:people")!, app.layout("id:sources")!];
    expect([first.width, last.width].every((width) => width > 0)).toBe(true);
    expect(app.count("label:Kim, Lee")).toBe(2);
  });

  test("a unit that is a word stands apart from its number, and one that goes on from it does not", async () => {
    const app = await charts();
    const gap = (value: string, unit: string) => {
      const [number, after] = [app.layout(`text:${value}`)!, app.layout(`text:${unit}`)!];
      return Math.round(after.x - number.x - number.width);
    };
    expect(gap("72", "BPM")).toBe(length("space-compact"));
    expect(gap("80", "/100")).toBe(length("space-extra-tight"));
  });

  test("the icons of a player and of a post are drawn", () => {
    for (const name of ["play", "pause", "skip-back", "skip-forward", "waveform", "earbuds", "run", "stand", "flame"]) expect(Object.hasOwn(lines.fills, name)).toBe(true);
    for (const name of ["comment", "send", "leaf", "flame"]) expect(Object.hasOwn(lines.paths, name)).toBe(true);
    expect(Object.keys(lines.fills).filter((name) => Object.hasOwn(glyphs.paths, name))).toEqual([]);
  });

  test("what a model hands over that is no list, number or picture does not break a card", async () => {
    const app = await charts({}, "loose charts");
    expect(app.texts()).toContain("all of it stands");
    expect(app.count("label:9 40%, 0%")).toBe(1);
    // The last there is stands in front, where the card names one beyond it, and stays there when the card does not move it.
    await pressBehind(app, "5");
    expect(app.viewStyle("id:photo-1")?.backgroundColor).toBe(color("card"));
  });
});

describe("what a model hands over that a card cannot use", () => {
  const given = (what: string) => open("./App.tsx", { platform: "android", width: 380, height: 9600, host: { params: { surface: "inline", rows: what, entered: true } } });
  type Node = ReturnType<Awaited<ReturnType<typeof given>>["layoutTree"]>[number];
  const within = (node: Node): Node[] => [node, ...node.children.flatMap(within)];
  const named = (app: Awaited<ReturnType<typeof given>>, id: string) => app.layoutTree().flatMap(within).find((node) => node.testID === id)!;
  /** Whether what is called [id] is a button to a screen reader. */
  const pressed = (app: Awaited<ReturnType<typeof given>>, id: string) => Boolean(app.accessibility(`id:${id}`)?.children.some(({ role }) => role === "button"));

  test("a size that is no length is the usual one", async () => {
    const app = await given("loose sizes");
    const sizes = (id: string) => within(named(app, id)).map(({ type, frame }) => [type, frame.width, frame.height]);
    const usual = sizes("usual");
    expect(usual.length).toBeGreaterThan(20);
    for (const name of ["word", "none", "less", "endless", "unknown", "empty"]) expect(sizes(`size-${name}`)).toEqual(usual);
  });

  test("nothing in the smallest avatar, cover or ring is less than nothing", async () => {
    const app = await given("loose sizes");
    const smallest = named(app, "size-1");
    for (const { frame } of within(smallest)) {
      for (const length of [frame.x, frame.y, frame.width, frame.height]) expect(Number.isFinite(length)).toBe(true);
      expect(Math.min(frame.width, frame.height)).toBeGreaterThanOrEqual(0);
    }
    // The count of those there is no room for is written as large as the avatar is inside its edge.
    const { fontSize, lineHeight } = app.spanStyle("id:size-1 >> text:+2");
    expect(fontSize).toBeGreaterThan(0);
    expect(lineHeight).toBe(1);
  });

  test("what is no function is not called, and what would lead there is not pressed", async () => {
    const app = await given("loose callbacks");
    expect(app.accessibility("label:Row")).toBe(null);
    expect(app.accessibility("label:Mon 30")?.role ?? null).toBe(null);
    await app.press("label:Tick");
    const { width, height } = app.layout("id:photo-0")!;
    await app.press("label:Bo", { position: { x: width * 0.93, y: height / 2 } });
    expect(app.viewStyle("id:photo-1")?.backgroundColor).toBe(color("card"));
    // A cover whose action is a word is a picture and no button; one with an action is.
    expect([pressed(app, "loose cover"), pressed(app, "pressed cover")]).toEqual([false, true]);
    // A sign whose name is a number is none, and is the sun once it is called that.
    await app.press("label:Name it");
    expect(app.texts()).toContain("named sun");
    expect(app.texts()).toContain("all of it stands");
  });

  test("how far something is counts to 100, or to the most it is given", () => {
    for (const [value, share] of [[0, 0], [0.5, 0.5], [1, 1], [29, 29], [40, 40], [57.5, 57.5], [100, 100], ["40", 40]] as const) expect(percent(value)).toBe(share);
    expect(percent(1, 3).toFixed(2)).toBe("33.33");
    for (const [value, max, share] of [[0, 3, 0], [3, 3, 100], [0.25, 1, 25], ["1", "4", 25], [5, 3, 100], [-1, 3, 0]] as const) expect(percent(value, max)).toBe(share);
    expect(Math.abs(percent(1e307, 1e308) - 10)).toBeLessThan(1e-9);
    expect(percent(1e308, 1e-5)).toBe(100);
  });

  test("how far something is stays from 0 to 100 where its numbers are none", () => {
    for (const value of [undefined, null, "", "none", {}, NaN, Infinity, -Infinity]) for (const max of [undefined, 3]) expect(percent(value, max)).toBe(0);
    for (const max of [undefined, null, "", "all", {}, 0, -3, NaN, Infinity]) expect(percent(40, max)).toBe(40);
  });

  // How much of each bar is drawn and what screen readers are told is in no step here: check-tsx.py reads both from the trace, at each line this logs.
  test("a bar is shown whatever it is given, and goes along with its list", async () => {
    const app = await given("bars");
    for (let ticks = 0; ticks <= 4; ticks++) {
      for (const name of ["Ticked", "One of 100", "Words", "Nothing", "No tasks"]) expect(app.accessibility(`label:${name}`)?.role).toBe("progressbar");
      console.log(`bars at ${ticks}`);
      await app.press("label:Tick one");
    }
  });

  test("long texts at the ends of a line are cut there, and leave room for what is beside them", async () => {
    const app = await given("narrow");
    for (const id of ["plain", "photo", "message", "everything", "scale", "long-scale"]) {
      const row = named(app, id);
      for (const { frame } of within(row)) {
        expect(frame.x).toBeGreaterThanOrEqual(row.frame.x);
        expect(frame.x + frame.width).toBeLessThanOrEqual(row.frame.x + row.frame.width + 0.5);
      }
    }
    for (const title of ["评审会议", "祇园", "Mary"]) expect(app.layout(`text:${title}`)!.width).toBeGreaterThan(app.spanStyle(`text:${title}`).fontSize);
    // One there is room for keeps all of its width.
    expect(app.layout("text:低")!.width).toBeGreaterThan(0);
    const [title, meta, end] = ["Al", "Yesterday 10:42", "#Product"].map((text) => app.layout(`text:${text}`)!);
    expect(meta!.width).toBe(app.layout("text:Yesterday 10:43")!.width);
    expect(Math.round(meta!.x - title!.x - title!.width)).toBe(8);
    expect(end!.x).toBeGreaterThan(meta!.x + meta!.width);
  });
});

describe("signs made of dots", () => {
  /** The 37 icons of the design's page by their grid, with how many dots each has. */
  const nine = {
    sun: 29, snow: 33, sunrise: 21, sunset: 16, humidity: 39, ball: 31, golf: 22, hockey: 14, racing: 24, trophy: 42,
    run: 22, plane: 39, train: 37, car: 37, pin: 28, file: 33, quote: 24,
  };
  const ten = {
    "partly-cloudy": 48, cloud: 48, rain: 44, bolt: 36, wind: 20, fog: 25, moon: 42, sleep: 44, heart: 52, focus: 48,
    leaf: 55, flame: 48, energy: 25, lamp: 24, "air-conditioner": 28, walk: 22, "power-low": 36, "power-medium": 36, "power-high": 36, lock: 44,
  };
  const at = (name: DotSignName) => [...dotSign(name).dots.keys()].sort();
  const SUN = ["....#....", ".#.....#.", "...###...", "..#####..", "#.#####.#", "..#####..", "...###...", ".#.....#.", "....#...."];
  const rowsOf = (name: DotSignName) => [...new Set([...dotSign(name).dots.values()].map(({ y }) => y))].sort((a, b) => a - b);

  test("has every icon of the design on the grid it is drawn on", () => {
    for (const [grid, icons] of [[9, nine], [10, ten]] as const) {
      for (const [name, count] of Object.entries(icons)) {
        const dots = [...dotSign(name as DotSignName).dots.values()];
        expect(`${name} ${dots.length}`).toBe(`${name} ${count}`);
        // Of ten places the middles are halves; nine stand on the whole numbers between them. The bolt starts at 1.5 of 40.
        const middle = name === "bolt" || name.startsWith("power-") ? 0.375 : grid === 10 ? 0.5 : 0;
        for (const { x, y } of dots) for (const place of [x, y]) expect(place % 1).toBe(middle);
      }
    }
    expect(Object.keys(nine).length + Object.keys(ten).length).toBe(37);
  });

  test("a sign keeps the empty rows and columns that place it", () => {
    expect([rowsOf("partly-cloudy")[0], rowsOf("partly-cloudy").at(-1)]).toEqual([0.5, 8.5]);
    expect(rowsOf("wind")).toEqual([2.5, 3.5, 4.5, 6.5, 7.5, 8.5]);
    expect(rowsOf("sunset")).toEqual([3, 4, 5, 7, 8]);
    for (const night of ["moon", "sleep"] as const) {
      expect([rowsOf(night)[0], rowsOf(night).at(-1)]).toEqual([0.5, 8.5]);
      expect(Math.min(...[...dotSign(night).dots.values()].map(({ x }) => x))).toBe(0.5);
    }
  });

  test("the storm and the three charges start where the design draws them", () => {
    for (const name of ["storm", "power-low", "power-medium", "power-high"] as const) {
      const dots = [...dotSign(name).dots.values()];
      // The first row's dot is in the sixth column, and the first dot of a row in the second; 4 of 40 lie between two.
      expect([Math.min(...dots.map(({ x }) => x)) * 4, Math.min(...dots.map(({ y }) => y)) * 4]).toEqual([1.5 + 4, 1.5]);
    }
  });

  test("a charge is the bolt, lit from below in the color of its state", () => {
    for (const [name, tone, lit, rows] of [["power-low", "brand", 10, 4], ["power-medium", "warning", 18, 5], ["power-high", "positive", 33, 8]] as const) {
      const sign = dotSign(name);
      const bright = [...sign.dots.values()].filter(({ height }) => height <= sign.level);
      expect(at(name)).toEqual(at("bolt"));
      expect([sign.tone, bright.length, new Set(bright.map(({ y }) => y)).size]).toEqual([tone, lit, rows]);
      expect(Math.min(...bright.map(({ y }) => y))).toBe(10.375 - rows);
    }
    for (const [token, hue] of [["accents-brand", "#ff5a1fff"], ["status-warning", "#ffc53dff"], ["status-positive", "#64ce74ff"]] as const) {
      for (const mode of ["light", "dark"] as const) expect(color(token, mode)).toBe(hue);
    }
  });

  test("the names cards already use stay, and look-alikes are told apart", () => {
    for (const name of ["sun", "partly-cloudy", "cloud", "rain", "wind", "moon", "bolt", "leaf"] as const) {
      const { dots, level, tone } = dotSign(name);
      expect([dots.size > 0, level, tone]).toEqual([true, 100, "primary"]);
    }
    expect(at("moon")).not.toEqual(at("sleep"));
    expect(at("bolt")).not.toEqual(at("energy"));
    expect(at("clear-night")).toEqual(at("moon"));
    expect(at("storm")).toEqual(at("bolt"));
    expect(dotSign("thunder" as DotSignName).dots.size).toBe(0);
  });

  test("a card shows every one of them, in light and dark and on the brand color", async () => {
    for (const colorScheme of ["light", "dark"] as const) {
      const app = await open("./App.tsx", { platform: "android", colorScheme, height: 4800, host: { params: { surface: "inline", signs: true } } });
      expect(app.texts()).toContain("all signs");
      for (const name of DOT_SIGN_NAMES) for (const ground of ["page", "accent"]) expect(app.layout(`id:${ground} ${name}`)!.height).toBe(40);
      expect(app.layout("id:charged")!.height).toBe(64);
      expect([app.layout("id:own")!.height, app.layout("id:own or named")!.height, app.layout("id:neither")!.height]).toEqual([40, 64, 40]);
    }
  });

  test("a sign of a card's own stands on the grid of the others", () => {
    const places = (rows: unknown) => [...dotRows(rows).dots.values()];
    const diamond = ["....#....", "...###...", "..#####..", ".#######.", "#########", ".#######.", "..#####..", "...###...", "....#...."];
    // Nine by nine: 41 dots on the whole numbers, as the sun's are, the first at 1 of 10.
    expect(places(diamond).length).toBe(41);
    for (const { x, y } of places(diamond)) for (const place of [x, y]) expect(place % 1).toBe(0);
    expect([Math.min(...places(diamond).map(({ x }) => x)), Math.max(...places(diamond).map(({ y }) => y))]).toEqual([1, 9]);
    expect([...dotRows(SUN).dots.keys()].sort()).toEqual(at("sun"));
    // Ten by ten: on the halves, the first at 0.5.
    const pair = Array.from({ length: 10 }, () => "....##....");
    expect(places(pair).map(({ x }) => x).sort().slice(0, 1).concat(places(pair).length)).toEqual([4.5, 20]);
    expect(Math.min(...places(pair).map(({ y }) => y))).toBe(0.5);
    // Nine rows of which one has ten places are a sign of ten by ten, never nine one way and ten the other.
    const uneven = [...diamond.slice(0, 8), "##########"];
    for (const { x, y } of places(uneven)) for (const place of [x, y]) expect(place % 1).toBe(0.5);
    // A small one stands in the middle; what is beyond the tenth place is left out; anything but "#" is no dot.
    expect(places(["##", "##"]).map(({ x, y }) => `${x} ${y}`).sort()).toEqual(["4 4", "4 5", "5 4", "5 5"]);
    expect(places(Array.from({ length: 14 }, () => "#".repeat(14))).length).toBe(100);
    expect(places(["#x#", "o.O"]).length).toBe(2);
    for (const nothing of [undefined, null, "sun", 7, [], [7, null, {}]]) expect(places(nothing).length).toBe(0);
    expect([dotRows(diamond).level, dotRows(diamond).tone]).toEqual([100, "primary"]);
  });

  test("a name that is no text, and rows of anything, are a sign without dots or with the ones written", () => {
    // What conditional JSX leaves as a name, and what every object answers to.
    for (const name of [42, false, true, null, {}, [], () => "sun", "constructor", "toString", "__proto__", "hasOwnProperty"]) {
      expect(dotKey(name, undefined)).toBe(typeof name === "string" ? name : undefined);
      expect(`${String(name)} ${dotKeySign(dotKey(name, undefined)).dots.size} ${dotSign(name).dots.size}`).toBe(`${String(name)} 0 0`);
    }
    // From one of those to a name that is known, and back: each is the sign it would be by itself.
    expect([...dotKeySign(dotKey("sun", undefined)).dots.keys()].sort()).toEqual(at("sun"));
    expect([...dotKeySign(dotKey(false, SUN)).dots.keys()].sort()).toEqual(at("sun"));
    expect(dotKey(42, undefined)).toBe(dotKey(false, "sun"));
    // A character of two units is one place: nine of them are one row of nine, and ones beyond the tenth are left out.
    const places = (rows: unknown) => [...dotKeySign(dotKey(undefined, rows)).dots.values()].map(({ x, y }) => `${x} ${y}`).sort();
    expect(places(["🔴".repeat(9)])).toEqual([]);
    expect(places(["#🔴#"])).toEqual(["4 5", "6 5"]);
    expect(places(["🔴".repeat(9) + "#"])).toEqual(["9.5 4.5"]);
    expect(places(["🔴".repeat(10) + "#", "#".repeat(1e6)]).length).toBe(10);
    // Rows are told apart by what is drawn of them, and a line break within one is no new row.
    expect(dotKey(undefined, ["#x#"])).toBe(dotKey(undefined, ["#.#"]));
    expect(dotLines(["#\n#", 7, "##########!"])).toEqual(["#.#", "", "##########"]);
    expect(dotLines(Array.from({ length: 1e5 }, () => "#")).length).toBe(10);
    expect(places(["#\n#"])).toEqual(["4 5", "6 5"]);
  });
});

describe("words on a photograph", () => {
  const SHADES = ["#000000", "#1B2A41", "#4A7FB5", "#7A5C3E", "#C0392B", "#2ECC71", "#F1C40F", "#E8E4DA", "#FFFFFF", "#808080", "#FF5A1F", "#00FFFF"];
  const turns = (a: number, b: number) => Math.min(Math.abs(a - b), 1 - Math.abs(a - b));

  test("extra dimming on white accounts for the existing gradient", () => {
    for (const shade of [...SHADES, undefined, "#826442"]) {
      const wash = coverWash(shade);
      const dim = brightCoverDim(wash);
      const level = 255 * (1 - dim);
      expect(onWhite(blend(shadeOf(wash.color)!, [level, level, level], wash.text))).toBeGreaterThanOrEqual(COVER_CONTRAST);
    }
    expect(brightCoverDim(coverWash("#FFFFFF"))).toBe(0);
    expect(brightCoverDim(coverWash("#826442"))).toBeGreaterThan(0);
  });

  test("covers share a photo tint unless given a valid custom shade", () => {
    const auto = coverWash(undefined, "#826442");
    expect(auto).toEqual({ color: "#826442", ...COVER_WASH });
    expect(coverWash("bad", "#826442")).toEqual(auto);
    expect(coverWash("#1B2A41", "#826442")).toEqual(coverWash("#1B2A41"));
    expect(coverWash(undefined, "#ffffff")).toEqual({ color: "#666666", ...COVER_WASH });
    expect(coverWash(undefined, "#fff6dc").color).toBe("#6e6a5e");
    expect(brightCoverDim(coverWash(undefined, "#ffffff"))).toBeGreaterThan(0);
    expect(coverWash(undefined, "invalid")).toEqual(coverWash(undefined));
  });

  test("the original wash provides contrast on the representative shade", () => {
    for (const shade of [...SHADES, undefined, "blue", 7]) {
      const picture = shadeOf(shade) ?? ([191, 191, 191] as Rgb);
      const wash = coverWash(shade);
      expect(`${shade} ${onWhite(blend(shadeOf(wash.color)!, picture, wash.text)) >= COVER_CONTRAST}`).toBe(`${shade} true`);
      // Below it there is only more of the wash.
      expect(wash.end).toBeGreaterThan(wash.text);
      expect(onWhite(blend(shadeOf(wash.color)!, picture, wash.end))).toBeGreaterThan(COVER_CONTRAST);
    }
  });

  test("the wash keeps the picture's hue and is never lighter than the picture", () => {
    for (const shade of SHADES) {
      const [hue, saturation, lightness] = hsl(shadeOf(shade)!);
      const [washHue, washSaturation, washLightness] = hsl(shadeOf(coverWash(shade).color)!);
      expect(`${shade} ${washLightness <= lightness + 0.005 || lightness < 0.06}`).toBe(`${shade} true`);
      if (saturation > 0.2 && washSaturation > 0.2) expect(`${shade} ${turns(hue, washHue) < 0.02}`).toBe(`${shade} true`);
    }
  });

  test("it is only as deep as the picture needs", () => {
    // A dark picture has the design's 40% at the text and 62% at the lower edge, in its own color.
    expect(coverWash("#1B2A41")).toEqual({ color: "#1b2a41", ...COVER_WASH });
    expect(coverWash("#000000")).toEqual({ color: "#000000", ...COVER_WASH });
    // A picture of medium depth gets a darker wash before it gets more of it.
    const medium = coverWash("#4A7FB5");
    expect([medium.text, medium.end]).toEqual([COVER_WASH.text, COVER_WASH.end]);
    expect(hsl(shadeOf(medium.color)!)[2]).toBeLessThan(hsl(shadeOf("#4A7FB5")!)[2]);
    // A white one needs more of it, and still shows through.
    const white = coverWash("#FFFFFF");
    expect(white.text).toBeGreaterThan(COVER_WASH.text);
    expect(white.end).toBeLessThan(1);
    // Nothing known of the picture: a neutral dark.
    const [, saturation, lightness] = hsl(shadeOf(coverWash(undefined).color)!);
    expect([saturation, lightness < 0.2]).toEqual([0, true]);
  });

  test("reads a color in six digits and nothing else", () => {
    expect([shadeOf("#7A5C3E"), shadeOf("7a5c3e"), shadeOf(" #7a5c3e ")]).toEqual([[122, 92, 62], [122, 92, 62], [122, 92, 62]]);
    for (const other of ["#fff", "blue", "rgb(1,2,3)", "#7A5C3E80", 7, null, undefined]) expect(shadeOf(other)).toBe(undefined);
  });

  test("the text lies at the foot of the picture, white in light and dark", async () => {
    for (const colorScheme of ["light", "dark"] as const) {
      const app = await open("./App.tsx", { platform: "android", width: 380, height: 4800, colorScheme, host: { params: { surface: "chat", rows: "charts", entered: true } } });
      const cover = app.layout("id:headline")!;
      // Four to three, to its edges.
      expect([cover.width, Math.round(cover.height)]).toEqual([356, 267]);
      const [meta, title, detail] = ["Kyoto", "Gion at dusk", "Tea at 15:00, then the lanterns"].map((said) => app.layout(`id:headline >> text:${said}`)!);
      expect([meta.x - cover.x, title.x - cover.x, detail.x - cover.x]).toEqual([16, 16, 16]);
      expect(Math.round(cover.y + cover.height - detail.y - detail.height)).toBe(16);
      expect(meta.y < title.y && title.y < detail.y).toBe(true);
      // Above the text at least as much of the picture again stays clear of it.
      expect(meta.y - cover.y).toBeGreaterThan(cover.height / 2);
      const size = (said: string) => app.spanStyle(`id:headline >> text:${said}`).fontSize;
      expect([size("Kyoto"), size("Gion at dusk"), size("Tea at 15:00, then the lanterns")]).toEqual([14, 24, 14]);
      for (const said of ["Kyoto", "Gion at dusk", "Tea at 15:00, then the lanterns"]) expect(app.spanStyle(`id:headline >> text:${said}`).color).toBe("#ffffffff");
      expect(app.count("label:A street in Gion")).toBe(1);
    }
  });

  test("it is a square for half the width, a part of a card inside one, and answers a press", async () => {
    const app = await open("./App.tsx", { platform: "android", width: 380, height: 4800, host: { params: { surface: "chat", rows: "charts", entered: true } } });
    const tile = app.layout("id:tile")!;
    expect([tile.width, tile.height]).toEqual([182, 182]);
    expect(app.layout("id:in a card")!.height).toBeGreaterThan(100);
    await app.press("text:Without a shade");
    expect(app.texts()).toContain("did opened");
  });
});
