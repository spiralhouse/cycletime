# Contributing to CycleTime

Thank you for your interest in contributing to CycleTime! This document provides guidelines for contributing to the project, with a focus on maintaining high code quality and consistent commit practices.

## Table of Contents

- [Getting Started](#getting-started)
- [Commit Message Guidelines](#commit-message-guidelines)
- [Development Workflow](#development-workflow)
- [Code Quality Standards](#code-quality-standards)
- [Pull Request Process](#pull-request-process)

## Getting Started

1. **Fork the repository** and clone your fork:
   ```bash
   git clone https://github.com/your-username/cycletime.git
   cd cycletime
   ```

2. **Set up your development environment**:
   ```bash
   # You need JDK 21
   java -version
   ```
   The [development setup](docs/guides/development/development-setup.md) shows how to run your own build next to an installed CycleTime.

3. **Run tests to ensure everything works**:
   ```bash
   ./gradlew test
   ```

## Commit Message Guidelines

CycleTime uses [Conventional Commits](https://conventionalcommits.org/) specification. The build calculates its version from them, and the release notes are written from them.

### Format

```
<type>(<scope>): <subject>

<body>

<footer>
```

### Rules

#### Type (Required)
The commit type must be one of the following:

- **feat**: New features
- **fix**: Bug fixes
- **docs**: Documentation changes
- **style**: Code style changes (formatting, whitespace, etc)
- **refactor**: Code refactoring without changing functionality
- **perf**: Performance improvements
- **test**: Adding or modifying tests
- **build**: Build system changes (gradle, dependencies)
- **ci**: CI/CD configuration changes
- **chore**: Other changes (maintenance, dependencies)
- **revert**: Reverting previous commits

#### Scope (Optional)
The scope provides additional context about the affected area:

- **auth**: Authentication and authorization
- **api**: REST API endpoints
- **ui**: User interface components
- **db**: Database-related changes
- **ci**: CI/CD pipeline changes
- **docs**: Documentation updates
- **test**: Test-related changes

#### Subject (Required)
- Use imperative mood: "add" not "added" or "adds"
- Start with lowercase letter
- Maximum 50 characters
- No trailing period
- Be concise but descriptive

#### Body (Optional)
- Wrap at 72 characters
- Explain **what** and **why**, not **how**
- Leave blank line between subject and body
- Use imperative mood

#### Footer (Optional)
- Include breaking changes: `BREAKING CHANGE: <description>`
- Reference issues: `Closes #123`, `Fixes #456`, `Refs #789`

### Examples

#### Simple feature (minor version)
```
feat(auth): add OAuth2 integration

Implement Google OAuth2 authentication flow for user login.
This replaces the previous basic auth system.

Closes #123
```
*Raises the minor version (0.1.0 → 0.2.0)*

#### Bug fix (patch version)
```
fix(api): handle null response in user endpoint

The /api/users endpoint could return null when user
data was not found, causing client applications to crash.
Now returns 404 with proper error message.

Fixes #456
```
*Raises the patch version (0.1.0 → 0.1.1)*

#### Breaking change (major version)
```
feat!: drop support for Node.js 16

Node.js 16 reaches end-of-life and we need features
from Node.js 18+ for improved performance.

BREAKING CHANGE: Node.js 18 or higher is now required
```
*Raises the major version (0.1.0 → 1.0.0)*

#### Alternative breaking change syntax
```
feat(api): redesign session management

Implement new session architecture with improved security
and better performance characteristics.

BREAKING CHANGE: Session token format has changed. Existing
sessions will be invalidated and users must re-authenticate.

Closes #789
```
*Raises the major version too*

#### Documentation (no version change)
```
docs: update installation instructions

Add missing step for database migration and clarify
JDK version requirements.
```
*Leaves the version as it is*

#### Build system (no version change)
```
build: upgrade gradle to version 8.5

Improves build performance and adds support for
new Kotlin compiler features.
```
*Leaves the version as it is*

#### Security fix (patch version)
```
fix(security): patch authentication bypass vulnerability

Address critical security issue where malformed JWT tokens
could bypass authentication checks.

SECURITY: Fixes CVE-2024-XXXX authentication bypass
Closes #SECURITY-123
```
*Raises the patch version*

#### Performance improvement (minor version)
```
perf(db): optimize query performance for large datasets

Implement connection pooling and query result caching
to improve response times by 60% for data-heavy operations.

Closes #456
```
*Raises the minor version*

### Version Impact

| Commit Type | Changes | Example |
|-------------|---------|---------|
| `fix:` | the last number | `fix(api): handle null user data` |
| `feat:` | the middle number | `feat(auth): add OAuth2 support` |
| `BREAKING CHANGE:` or `!` | the first number | `feat!: redesign API endpoints` |
| `docs:`, `style:`, `test:` | nothing | |

This is the version of builds. The version of a release is chosen by the person who makes it.

## Development Workflow

### Branch Naming

Follow the established conventions:
- `feat/spi-XXX-description` - New features
- `fix/spi-XXX-description` - Bug fixes
- `docs/description` - Documentation changes
- `refactor/description` - Code refactoring

### Testing

Before submitting your changes:

```bash
# Run all tests
./gradlew test

# Run specific test suites
./gradlew unitTest           # Fast unit tests
./gradlew integrationTest    # Database integration tests
./gradlew systemTest        # End-to-end performance tests

# Run code quality checks
./gradlew detekt

# Check test coverage
./gradlew koverVerify
```

### Local Development

```bash
# Start development server
./gradlew run

# Build application
./gradlew build

# Build Docker image
docker build -t cycletime:dev .
```

## Code Quality Standards

### Architecture Guidelines

- Follow Domain-Driven Design principles
- Use dependency injection (Ktor native DI)
- Write testable code with proper abstractions
- Maintain clear separation of concerns

### Testing Requirements

- **Unit tests**: 100% coverage of business logic
- **Integration tests**: All database operations
- **System tests**: Critical user workflows
- All tests must be deterministic and fast

### Code Style

- Follow Kotlin coding conventions
- Use detekt for static analysis
- All code must pass detekt checks
- Maintain consistent formatting

## Pull Request Process

1. **Create descriptive PR title**:
   ```
   feat(auth): implement OAuth2 integration with Google
   ```

2. **Fill out PR template** with:
   - Summary of changes
   - Testing approach
   - Breaking changes (if any)
   - Documentation updates

3. **Ensure all checks pass**:
   - ✅ Commit message validation
   - ✅ All tests pass
   - ✅ Code quality checks
   - ✅ Security scans
   - ✅ Build succeeds

4. **Request review** from maintainers

5. **Address feedback** and update as needed

6. **Squash commits** if requested to maintain clean history

### PR Requirements

- All CI checks must pass
- At least one approving review
- No merge conflicts
- Up-to-date with main branch

## Release Process

Merging a pull request into `main` publishes nothing. CI tests and builds it.

A maintainer starts a release by hand, and a reviewer has to approve it before anything is public. How this works is in the [release guide](docs/guides/operations/release-process-guide.md). What CI checks is in [CI/CD pipeline](docs/concepts/cicd/cicd-pipeline-concept.md).

Your commit messages matter for this: the release notes are written from them.

## Getting Help

- **Issues**: Use GitHub Issues for bugs and feature requests
- **Discussions**: Use GitHub Discussions for questions
- **Documentation**: Check `docs/` directory for detailed guides
- **Examples**: See existing code for patterns and conventions

## Code of Conduct

Please note that this project is released with a Contributor Code of Conduct. By participating in this project you agree to abide by its terms.

---

Thank you for contributing to CycleTime! 🚀