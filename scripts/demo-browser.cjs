const assert = require("node:assert/strict");
const fs = require("node:fs/promises");
const net = require("node:net");
const os = require("node:os");
const path = require("node:path");
const {spawn} = require("node:child_process");
const {once} = require("node:events");
const {chromium, firefox} = require("playwright");

const cwd = path.resolve(__dirname, "..");
const pause = ms => new Promise(resolve => setTimeout(resolve, ms));
async function poll(check) {
    for (let i = 0; i < 240; i++) {
        if (await check()) return;
        await pause(50);
    }
    throw new Error("Timed out waiting for expected state");
}
async function availablePort() {
    const probe = net.createServer().listen(0, "127.0.0.1");
    await once(probe, "listening");
    const {port} = probe.address();
    await new Promise(resolve => probe.close(resolve));
    return port;
}
async function stop(child) {
    if (child && child.exitCode === null && child.signalCode === null) {
        const closed = once(child, "exit");
        child.kill();
        await closed;
    }
}

async function scenario(engine, language, width) {
    const ru = language === "ru";
    const dir = await fs.mkdtemp(path.join(os.tmpdir(), "imageboard-demo-"));
    const baseConfig = JSON.parse(await fs.readFile(path.join(cwd, "imageboard.json"), "utf8"));
    const port = await availablePort();
    baseConfig.language = language;
    baseConfig.network = {bindAddress: "127.0.0.1", port};
    baseConfig.moderatorIp = "127.0.0.2";
    baseConfig.storage = {database: "test.sqlite", images: "images"};
    baseConfig.threadsPerPage = 2;
    baseConfig.boards[0].capacity = 2;
    baseConfig.boards[0].bumpLimit = 1;
    const config = path.join(dir, "site.json");
    await fs.writeFile(config, JSON.stringify(baseConfig));
    // A smallest ordinary PNG, not a copy of user data.
    const picture = Buffer.from(
        "iVBORw0KGgoAAAANSUhEUgAAAAIAAAACCAIAAAD91JpzAAAAEElEQVR4nGP4z8AARAwQCgAf7gP9i18U1AAAAABJRU5ErkJggg==",
        "base64"
    );
    const classpath = (await fs.readFile(path.join(cwd, "target/classpath.txt"), "utf8")).trim();
    let app, relay, browser;
    let relayPort;
    const origin = "http://127.0.0.1:" + port;
    const t = (en, localized) => ru ? localized : en;
    const button = (p, label) => p.getByRole("button", {name: label, exact: true});
    const body = p => p.getByRole("textbox", {name: t("Message text", "Текст сообщения"), exact: true});
    const reply = p => p.getByRole("textbox", {name: t("Reply text", "Текст ответа"), exact: true});
    async function start() {
        app = spawn("java", ["-cp", path.join(cwd, "target/classes") + path.delimiter + classpath,
            "com.kniazkov.imageboard.Main", config], {stdio: ["ignore", "ignore", "inherit"]});
        await poll(async () => (await fetch(origin + "/b").catch(() => null))?.ok);
    }
    async function attach(p) {
        const picker = p.waitForEvent("filechooser");
        await button(p, t("Choose an image", "Выбрать изображение")).click();
        await (await picker).setFiles({name: "demo.png", mimeType: "image/png", buffer: picture});
        await p.getByText(t("Image ready.", "Изображение готово."), {exact: true}).waitFor();
    }
    async function newThread(p, name, text) {
        await p.goto(origin + "/b");
        await button(p, t("Create thread", "Создать тред")).click();
        await p.getByRole("textbox", {name: t("Thread title", "Заголовок треда"), exact: true}).fill(name);
        await body(p).fill(text);
        await attach(p);
        await button(p, t("Publish thread", "Опубликовать тред")).click();
        await p.waitForURL(/\/_thread\?board=b&thread=/);
        return new URL(p.url());
    }
    async function answer(p, text) {
        await reply(p).fill(text);
        await button(p, t("Publish reply", "Опубликовать ответ")).click();
        await poll(async () => (await reply(p).inputValue()) === "");
    }

    try {
        await start();
        relay = spawn("python3", [path.join(__dirname, "loopback-peer.py"), String(port)],
            {stdio: ["ignore", "pipe", "inherit"]});
        relay.stdout.on("data", chunk => { relayPort = Number(String(chunk).trim()); });
        await poll(() => Number.isInteger(relayPort) && relayPort > 0);
        const moderatorOrigin = "http://127.0.0.1:" + relayPort;
        const external = engine.name() === "chromium" ? process.env.CHROMIUM_EXECUTABLE
            : process.env.FIREFOX_EXECUTABLE;
        browser = await engine.launch(external ? {executablePath: external} : {});
        const author = await browser.newPage({viewport: {width, height: 720}});
        const mod = await browser.newPage({viewport: {width, height: 720}});
        const board = await browser.newPage({viewport: {width, height: 720}});
        for (const page of [author, mod, board]) page.setDefaultTimeout(15000);
        await board.goto(origin + "/b");
        const first = await newThread(author, "First thread", "Synthetic opener");
        await board.getByText("First thread", {exact: true}).waitFor();
        // The image must fit its button. A mobile preview wraps below it; desktop reserves only the 12 px gap.
        for (const page of [author, board]) {
            const imageButton = button(page, t("Open image", "Открыть изображение")).first();
            const image = imageButton.locator("img");
            await image.evaluate(node => node.decode());
            const frame = await imageButton.boundingBox();
            const photo = await image.boundingBox();
            const text = await page.getByText("Synthetic opener", {exact: true}).boundingBox();
            assert(frame && photo && text);
            assert(photo.height <= frame.height + 1);
            assert(photo.y + photo.height <= frame.y + frame.height + 1);
            const gap = width < 500 ? text.y - frame.y - frame.height : text.x - frame.x - frame.width;
            assert(Math.abs(gap - 12) <= 1, `Unexpected image gap: ${gap}px at ${width}px`);
            assert(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth + 1));
        }
        await mod.goto(moderatorOrigin + first.pathname + first.search);
        await reply(author).fill("Pending local draft");
        await reply(author).focus();
        await reply(author).evaluate(node => {node.setSelectionRange(3, 5);node.demoIdentity = true;});
        await author.getByText("Synthetic opener", {exact: true}).evaluate(node => {
            node.demoMessage = true;
        });
        for (let i = 1; i <= 4; i++) await answer(mod, "Synthetic answer " + i + " >>1");
        await author.getByText(/^Synthetic answer 4/).waitFor();
        await author.evaluate(() => window.scrollTo(0, 0));
        await answer(mod, "Synthetic answer 5 >>1");
        await author.getByText(/^Synthetic answer 5/).waitFor();
        assert.equal(await author.evaluate(() => window.scrollY), 0);
        assert(await author.getByText("Synthetic opener", {exact: true}).evaluate(node => node.demoMessage));
        assert.equal(await reply(author).inputValue(), "Pending local draft");
        assert.deepEqual(await reply(author).evaluate(node => [node.demoIdentity, node.selectionStart, node.selectionEnd]),
            [true, 3, 5]);
        await board.getByText(/^Synthetic answer 5/).waitFor();
        await author.getByRole("link", {name: ">>6", exact: true}).waitFor();
        await board.getByRole("link", {name: ">>6", exact: true}).waitFor();
        assert.equal(await board.getByText(/^Synthetic answer 1/).count(), 0);
        await board.getByText(t("2 messages omitted", "Пропущено 2 сообщения"), {exact: false}).waitFor();
        const reference = author.getByRole("link", {name: ">>1", exact: true}).first();
        await reference.click();
        assert.equal(await reply(author).inputValue(), "Pending local draft");
        assert.equal(await author.getByRole("button", {name: t("Hide thread", "Скрыть тред")}).count(), 0);
        assert(!(await author.locator("body").innerText()).includes("IP:"));
        await button(mod, t("Block author", "Заблокировать")).first().click();
        await button(mod, t("Unblock author", "Разблокировать")).first().waitFor();
        await author.getByText(t("Upload unavailable: posting is blocked.", "Загрузка недоступна: публикация запрещена."),
            {exact: true}).waitFor();
        assert(await button(author, t("Publish reply", "Опубликовать ответ")).isDisabled());
        await button(mod, t("Unblock author", "Разблокировать")).first().click();
        await author.getByText(t("No image selected.", "Изображение не выбрано."), {exact: true}).waitFor();
        await button(mod, t("Hide message", "Скрыть сообщение")).last().click();
        await author.getByText(/^Synthetic answer 5/).waitFor({state: "hidden"});
        await button(mod, t("Restore message", "Восстановить сообщение")).last().click();
        await author.getByText(/^Synthetic answer 5/).waitFor();
        const thumbnail = await author.locator('img[src*="/_attachments/"]').first().getAttribute("src");
        assert.equal((await author.request.get(new URL(thumbnail, origin).href)).status(), 200);
        await button(mod, t("Hide thread", "Скрыть тред")).click();
        await author.getByRole("heading", {name: t("Thread hidden", "Тред скрыт"), exact: true}).waitFor();
        assert.equal((await author.request.get(new URL(thumbnail, origin).href)).status(), 404);
        await button(mod, t("Restore thread", "Восстановить тред")).click();
        await author.getByText("Synthetic opener", {exact: true}).waitFor();
        const second = await newThread(author, "Second", "Second opener");
        await answer(mod, "After bump limit >>1");
        await board.getByText(/^After bump limit/).waitFor();
        const top = await board.getByText("Second", {exact: true}).boundingBox();
        const older = await board.getByText("First thread", {exact: true}).boundingBox();
        assert(top.y < older.y);
        await newThread(author, "Third", "Third opener");
        await board.getByText("Third", {exact: true}).waitFor();
        await board.getByText("First thread", {exact: true}).waitFor({state: "hidden"});
        await mod.goto(moderatorOrigin + second.pathname + second.search);
        await button(mod, t("Hide thread", "Скрыть тред")).click();
        await board.getByText("First thread", {exact: true}).waitFor();
        await stop(app);
        await start();
        await board.goto(origin + first.pathname + first.search);
        await board.getByText("Synthetic opener", {exact: true}).waitFor();
        await answer(board, "After restart");
        await board.getByText("After restart", {exact: true}).waitFor();
        await board.getByText("№10", {exact: true}).filter({visible: true}).waitFor();
        console.log(`PASS ${engine.name()} ${language} ${width}: posting, live updates, moderation, persistence`);
    } catch (error) {
        for (const context of browser?.contexts() ?? []) {
            for (const page of context.pages()) {
                console.error(page.url(), (await page.locator("body").innerText()).slice(0, 500));
            }
        }
        throw error;
    } finally {
        await browser?.close();
        await stop(relay);
        await stop(app);
        await fs.rm(dir, {recursive: true, force: true});
    }
}

(async () => {
    await scenario(chromium, "ru", 1440);
    await scenario(firefox, "en", 390);
})().catch(error => { console.error(error); process.exitCode = 1; });
