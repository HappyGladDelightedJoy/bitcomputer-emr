FROM node:22-slim AS deps

# **yarn 을 쓴다. npm 이 아니다.**
#
# 이 레포는 yarn 전용이다(package.json 의 packageManager=yarn@4.12.0, lockfile
# 은 yarn.lock, package-lock.json 은 없다). 예전 Dockerfile 은 `npm install`
# 이었는데, npm 은 yarn.lock 을 읽지 못해 매번 의존성을 새로 해석했다. 그래서
# CI 가 yarn.lock 으로 검증한 트리와 이미지의 트리가 달랐다 - CVE 를 lockfile
# 에서 고쳐도(tar 7.5.22) 이미지에는 npm 이 뽑은 낡은 버전이 들어갔다
# (2026-09-03 스캔 게이트가 tar CRITICAL 로 막았다).
#
# corepack 으로 lockfile 에 박힌 yarn 버전을 그대로 쓰고, --immutable 로
# lockfile 을 바꾸지 못하게 한다. 이미지가 CI 와 같은 트리를 갖는다.
WORKDIR /app
RUN corepack enable
COPY package.json yarn.lock .yarnrc.yml ./
# yarnPath 가 가리키는 yarn 바이너리. 이게 없으면 corepack 이 받으려다
# ENOENT 로 죽는다(.yarnrc.yml 의 yarnPath 는 이 경로를 기대한다).
COPY .yarn/releases ./.yarn/releases
RUN yarn install --immutable

FROM node:22-slim AS build

WORKDIR /app
RUN corepack enable
COPY . .
# node_modules 를 COPY . . 뒤에 복사한다. 앞에 두면 COPY . . 의 빈/부분
# node_modules 가 deps 의 것을 덮어 next 바이너리가 사라진다(command not found).
COPY --from=deps /app/node_modules ./node_modules

# **빌드 인자를 두지 않는다.** 이 이미지는 AWS·GCP(DR)·로컬 어디서든 같은 것이다.
#
# 예전에는 두 개가 있었다. `NEXT_PUBLIC_API_BASE_URL` 은 API 주소를,
# `NEXT_PUBLIC_AI_FEATURES_ENABLED` 는 DR 여부를 받았다. `NEXT_PUBLIC_` 값은
# 번들에 박혀 기동 환경변수로 바뀌지 않으므로, 값이 다른 만큼 이미지가 갈라졌다 —
# 도메인마다 하나, DR 용으로 또 하나.
#
# 둘 다 없앴다. API 주소는 상대 경로로(services/http/client.ts), DR 여부는 서버가
# 낸 503 문구로 대체했다(config/AiFeatures.java). 이제 갈래가 하나다.
RUN yarn build

FROM node:22-slim AS runner

WORKDIR /app
ENV NODE_ENV=production
ENV PORT=3000
# runner 는 yarn 을 쓰지 않는다.
#
# yarn berry 는 .yarnrc.yml 과 .yarn/releases 가 있어야 도는데, runner 에
# 그걸 복사하면 또 하나의 의존이 된다. next 바이너리는 node_modules 에 이미
# 있으므로 직접 부른다 - yarn start 가 "project doesn't seem to have been
# installed" 로 죽던 문제가 사라진다(2026-09-03 dr stack).
COPY --from=build /app/package.json ./
COPY --from=build /app/node_modules ./node_modules
COPY --from=build /app/.next ./.next
COPY --from=build /app/public ./public

# base image 에 딸려 오는 전역 npm·corepack 을 지운다.
#
# runner 는 next 를 node 로 직접 부르므로 npm 도 corepack 도 쓰지 않는다. 그런데
# node:22-slim 의 /usr/local/lib/node_modules/npm 이 tar 7.5.11 을 번들하는데,
# 이게 CVE-2026-59873(CRITICAL, 7.5.19 에서 패치)이라 스캔 게이트가 이미지를
# 막았다(2026-09-03 main #22). 우리 앱 트리의 tar 은 7.5.22 로 이미 깨끗하다 -
# 막은 건 애플리케이션이 아니라 base image 가 얹은 도구였다. 쓰지 않는 도구를
# 지우면 pacote·sigstore 등 npm 번들 HIGH 들도 함께 사라진다.
RUN rm -rf /usr/local/lib/node_modules/npm /usr/local/lib/node_modules/corepack \
    /usr/local/bin/npm /usr/local/bin/npx /usr/local/bin/corepack

EXPOSE 3000
CMD ["node_modules/.bin/next", "start", "-p", "3000"]
