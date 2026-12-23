FROM rust:1-bookworm AS build
WORKDIR /src
COPY Cargo.toml Cargo.lock ./
COPY src ./src
RUN cargo build --release --locked --bin tato-sync

FROM debian:bookworm-slim
RUN apt-get update && apt-get install -y --no-install-recommends ca-certificates && rm -rf /var/lib/apt/lists/*
RUN useradd --system --uid 10332 --create-home service && mkdir /data && chown service /data
COPY --from=build /src/target/release/tato-sync /usr/local/bin/tato-sync
USER service
ENV TATO_DATA=/data
EXPOSE 8732
ENTRYPOINT ["tato-sync"]
CMD ["serve", "--bind", "0.0.0.0:8732"]
