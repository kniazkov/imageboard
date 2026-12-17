# Imageboard

Имиджборд на Widgets. На этом этапе репозиторий содержит сборку и тесты зависимостей, но ещё не запускает сайт.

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
