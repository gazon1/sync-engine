.PHONY: all setup build check test test-contract test-engine lint format detekt ktlint-check ktlint-format workflows workflows-check workflows-test actions-lock scripts-test docs clean

all: check

setup:
	mise install

build:
	./gradlew build

check: ktlint-check workflows-check workflows-test scripts-test
	./gradlew check

test: test-contract test-engine

test-contract:
	./gradlew :sync-contract:jvmTest
	python3 scripts/check-test-results.py --label sync-contract --min-tests 1 sync-contract/build/test-results/jvmTest

test-engine:
	./gradlew :sync-engine:jvmTest
	python3 scripts/check-test-results.py --label sync-engine --min-tests 1 sync-engine/build/test-results/jvmTest

lint: ktlint-check detekt

format: ktlint-format

detekt:
	./gradlew detektAll

ktlint-check:
	python3 scripts/ktlint-lint.py --require

ktlint-format:
	python3 scripts/ktlint-lint.py --format

workflows:
	python3 scripts/pkl-workflows.py generate

workflows-check:
	python3 scripts/pkl-workflows.py check

workflows-test:
	python3 scripts/pkl-workflows.py test

actions-lock:
	python3 scripts/update-actions-lock.py $(ACTION)

scripts-test:
	python3 -m unittest discover -s scripts/tests -p 'test_*.py'

docs:
	./gradlew :docs:dokkaGeneratePublicationHtml

clean:
	./gradlew clean
