.PHONY: all build check lint format docs clean

all: check

build:
	./gradlew build

check:
	./gradlew build check spotlessCheck detekt

lint:
	./gradlew spotlessCheck detekt

format:
	./gradlew spotlessApply

docs:
	./gradlew :docs:dokkaGeneratePublicationHtml

clean:
	./gradlew clean
