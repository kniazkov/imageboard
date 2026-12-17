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
