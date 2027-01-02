# Облачный посредник

Хранит зашифрованные кадры WM/1, пока получатель их не заберёт. Контракт и причины решений: [ADR-008](../../docs/adr/008-cloud-relay.md).

Развёрнута только закрытая тестовая среда (ниже), приложение к ней не обращается. Клиент лежит в `channel`, пакет `cloud`. Аккаунт Cloudflare для проверок на своём компьютере не нужен.

```bash
npm ci
npm run check
npm test
```

Нужен Node.js 24 или новее. Скрипты установки пакетов не нужны, поэтому подходит `npm ci --ignore-scripts`.

Клиент приложения с этим же кодом посредника (нужна Java, посредник запускается на `127.0.0.1` и потом останавливается):

```bash
node test/with-relay.mjs ../../gradlew -p ../.. :channel:test
```

Без посредника `RealRelayTest` пропускается. В Windows команду запускать из Git Bash через `bash ../../gradlew`.

## Тестовая среда

`wakemesh-relay-staging`, адрес `https://relay-staging.wakemesh.dev`. Только для выдуманных данных: группу создаёт тот, у кого есть `ENROLL_KEY`, остальным сервер отвечает 403. Данные лежат в Евросоюзе, журналы выключены.

Ключ есть в двух местах: секрет Worker и файл `ENROLL_KEY=…` в профиле того, кто разворачивает, вне репозиториев. В репозиторий, журналы и CI он не попадает. Ключ создаётся случайным, не короче 32 байт (например, `openssl rand -base64 32`): число попыток его угадать сервер не ограничивает. Развёртывание ручное, с компьютера, где выполнен `wrangler login`:

```bash
npx wrangler deploy --env staging --dry-run
npm run deploy:staging
# только в первый раз или при замене ключа
npx wrangler secret put ENROLL_KEY --env staging
```

Без `--env staging` ничего не разворачивайте: верхний уровень `wrangler.jsonc` нужен только локальным тестам.

Проверка клиентом приложения, из корня репозитория, с ключом из файла:

```bash
WAKEMESH_RELAY_URL=https://relay-staging.wakemesh.dev \
WAKEMESH_ENROLL_KEY="$(sed -n 's/^ENROLL_KEY=//p' <файл с ключом> | tr -d '\r')" \
  ./gradlew :channel:test --rerun --tests 'dev.wakemesh.channel.cloud.RealRelayTest'
```

Каждый прогон создаёт маленькие группы и после каждого теста удаляет их. Группа прерванного прогона исчезнет сама через 90 дней.

Откат на прошлую версию: `npx wrangler rollback --env staging`. Закрыть среду совсем, вместе с данными: `npx wrangler delete --env staging`.
