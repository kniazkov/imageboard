# Imageboard

Имиджборд на Widgets с открытым списком досок.

## Сборка

Нужны JDK 21, Maven 3.9 и доступ к Maven Central. Зависимость Openize HEIC от Widgets загружается из репозитория Aspose, как в примере потребителя Widgets.

```sh
mvn verify
```

Чтобы проверить чистый клон без локально установленных библиотек:

```sh
mvn -B -ntp "-Dmaven.repo.local=$(mktemp -d)" verify
```

Код приложения размещается в `src/main/java`, ресурсы в `src/main/resources`, тесты в `src/test/java`. Проверка Maven требует заголовок с авторством Ivan Kniazkov в исходниках и тестах. Рабочие данные держите в `data/`, изображения в `uploads/`; оба каталога исключены из Git.

Лицензия: [MIT](LICENSE).

## Конфигурация

При запуске программа заново читает `imageboard.json` в UTF-8. Чтобы запустить с другим
файл, передайте путь первым аргументом. Изменения не требуют перекомпиляции.

```sh
mvn -B -ntp compile org.apache.maven.plugins:maven-dependency-plugin:3.7.0:build-classpath -Dmdep.outputFile=target/classpath.txt
java -cp "target/classes:$(cat target/classpath.txt)" com.kniazkov.imageboard.Main
```

Без аргументов загружается файл из корня проекта. Для другого файла добавьте путь после имени класса. По умолчанию сайт доступен по
http://127.0.0.1:8080/. Остановка: Ctrl+C. Ошибка конфигурации прерывает запуск с кодом 1.

| Поле | Что задаёт |
| --- | --- |
| `language`, `moderatorIp` | `ru` или `en`; IP единственного модератора, без DNS-имён |
| `network.bindAddress`, `network.port` | IP слушателя и порт 1–65535 |
| `storage.database`, `storage.images` | Файл SQLite и отдельный каталог изображений; относительные пути считаются от каталога JSON |
| `threadsPerPage` | Число тредов в начальной и каждой следующей порции |
| `text.maxTitleChars`, `text.maxMessageChars` | Границы длины заголовка и сообщения в символах |
| `images.maxUploadBytes` | Максимум байт входного файла |
| `images.main`, `images.thumbnail` | Независимые `maxWidth` и `maxHeight` в пикселях, `maxBytes` в байтах |
| `boards[]` | Непустой список: уникальный `code` для адреса (например, `b` → `/b`), `title`, `description`, `capacity` в тредах и `bumpLimit` в ответах |

Все пределы положительные целые, кроме `bumpLimit`: значение 0 отключает подъём треда ответами.

## Данные

При первом запуске SQLite-файл из `storage.database` и его родительский каталог
создаются автоматически. При остановке Widgets закрывает подписки страниц и БД.
Код доски в записи не меняется при перестановке или удалении доски в JSON. Ссылки
на файлы хранятся отдельно от содержимого: изображения остаются в каталоге
`storage.images`, который не публикуется как статика. Публикация сообщений будет
добавлена отдельно.

## Модерация по IP

В прямом запуске приложение видит IP непосредственного TCP-соединения.
Страница привязана к этому адресу. Только точный IP из `moderatorIp` получает
права модератора, а публикации при отсутствии адреса запрещены. Параметры URL и
заголовки переадресации не используются для определения прав или автора.

Не ставьте перед приложением общий прокси с IP, указанным как IP модератора:
в прямой модели все его клиенты будут видны под адресом прокси. До явной
поддержки доверенных прокси запускайте модерацию через прямое соединение.

Блокировка бессрочная и действует на всех досках. Она не закрывает чтение и не
меняет старые публикации. Новые записи проверяются повторно при коммите.

## Обработка изображений

JPEG, PNG, GIF и HEIC распознаются по содержимому. Входной лимит настраивается
в байтах, с верхней границей 32 МиБ политики декодера. Основная копия и миниатюра
независимо обрабатываются из одного исходника. Если анимация GIF не помещается
в лимит конкретной копии, её заменяет первый кадр. Пара появляется на диске вместе
под серверным ключом, в каталогах `main` и `thumbnail`. HTTP-загрузки и публикация
обработанных вложений будут подключены отдельно.

### Разметка сообщений

Используется короткий режим Markdown из Widgets: одна новая строка даёт перенос,
`> цитата` в начале строки выделяется зелёным, `**жирный**`, `*курсив*`,
`~~зачёркнутый~~`, `__подчёркнутый__`, `||спойлер||`, обратные кавычки
для кода и блоки на тройных обратных кавычках. HTML остаётся текстом.
Ссылки на веб-страницы можно писать обычным URL с `http://` или `https://`
либо как `[подпись](https://example.org)`.

`>>123` ссылается на глобальный номер сообщения даже с другой доски.
В коде, при экранировании через `\>` и для недоступной цели эта запись
не становится ссылкой. Один ответ даёт не более одной обратной ссылки на цель,
даже если её номер упомянут несколько раз.

Message links open the exact post on its full thread page, including replies omitted
from a preview. Backlinks below posts update live and respect each viewer's access.
Opening a link scrolls and briefly highlights the target once; a missing post does
not move the page. Within the same thread, text links and backlinks keep the reply draft,
including selection and any prepared image. The message number button still inserts a reference.

Ссылки открывают конкретное сообщение на полной странице треда, даже если ответа
нет в предпросмотре. Обратные ссылки обновляются с учётом прав читателя. При входе
цель однократно прокручивается и подсвечивается; отсутствующая цель не вызывает
прокрутку. Ссылки внутри треда сохраняют черновик ответа, выделение и вложение.
Кнопка с номером сообщения по-прежнему вставляет ссылку в редактор.

Moderators can hide or restore a whole thread or an individual message on either
the board or the thread page. These are separate settings: restoring a thread
does not restore its individually hidden replies.

Модератор может скрыть или восстановить тред целиком либо отдельное сообщение
на доске и в треде. Восстановление треда не восстанавливает отдельно скрытые ответы.

A moderator can also block or unblock an author from the message header.
Blocking applies to new publications across all boards; it does not hide past posts.

Модератор может заблокировать или разблокировать автора из заголовка сообщения.
Блокировка запрещает новые публикации на всех досках, но не скрывает старые записи.

## Сквозная демонстрация / End-to-end demo

Из чистого клона на Linux запусти команды ниже. Нужны JDK 21, Maven,
Python 3 и Node.js 22. Playwright и браузеры ставятся во временный каталог,
не в проект. Для Chromium и Firefox понадобятся стандартные системные
зависимости Playwright.

From a clean Linux clone, run the following with JDK 21, Maven, Python 3 and
Node.js 22. Playwright is installed to a temporary directory. Chromium and
Firefox require their normal Playwright system dependencies.

```sh
mvn -B -ntp verify
mvn -B -ntp compile org.apache.maven.plugins:maven-dependency-plugin:3.7.0:build-classpath -Dmdep.outputFile=target/classpath.txt
tools="$(mktemp -d)"
trap 'rm -rf "$tools"' EXIT
npm install --prefix "$tools" playwright@1.62.1
export NODE_PATH="$tools/node_modules" PLAYWRIGHT_BROWSERS_PATH="$tools/browsers"
"$tools/node_modules/.bin/playwright" install chromium firefox
node scripts/demo-browser.cjs
```

Сценарий запускает настоящее приложение с отдельными SQLite и изображениями
для каждой проверки. Сервер слушает только loopback. Посетитель виден ему как
`127.0.0.1`, а локальный тестовый прокси подключается от адреса модератора
`127.0.0.2`. Это часть теста, не конфигурация для развёртывания. Chromium
проверяет русскую страницу на 1440 px, Firefox английскую на 390 px.
В конце процессы и временные данные удаляются.

При записи `ThreadPublication` подтверждает изменения одним `Database.commit`.
`LiveRecordSet` доставляет снимки в `Visibility` и `MessageReferences`;
`BoardOverview` обновляет карточки и пропуски, а `MessageList` переиспользует
существующий `MessageBlock` по номеру. Поэтому отдельный `ReplyForm` сохраняет
черновик, пока другой клиент пишет. Модель `Moderation.Publication` обновляет
доступность форм; сервер проверяет блокировку повторно при записи.

The demo uses real pages and separate synthetic databases with a loopback-only
moderator peer. It follows `Database.commit` through `LiveRecordSet` snapshots
to board cards, reply blocks and backlinks. The reply form is independent of
the message list. Moderation changes propagate to open pages, and posting
policy is rechecked at commit. Temporary servers and data are removed at exit.
