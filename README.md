![EVA](doc/wallpaper.jpg)
==========
[![Build Status](https://github.com/razz-team/eva/actions/workflows/main_build.yml/badge.svg)](https://github.com/razz-team/eva/actions)
[<img src="https://img.shields.io/maven-central/v/team.razz.eva/eva-domain.svg?label=latest%20release"/>](https://search.maven.org/search?q=g:team.razz.eva%20OR%20g:team.razz.eva)

Welcome to Eva! It is a Kotlin open-source framework that helps you write your code in DDD style using the CQRS approach.


## Getting started

Declare Eva dependencies in your project:

```kotlin
dependencies {
    implementation("team.razz.eva:eva-uow:$eva_version")
    implementation("team.razz.eva:eva-repository:$eva_version")
    implementation("team.razz.eva:eva-persistence-jdbc:$eva_version")

    // params serialization - pick one:
    implementation("team.razz.eva:eva-uow-params-kotlinx:$eva_version") // kotlinx.serialization
    // implementation("team.razz.eva:eva-uow-params-jackson:$eva_version") // jackson
}
```

For snapshot versions you also need to add the Sonatype snapshots repository:
```kotlin
repositories {
    maven { url = URI.create("https://central.sonatype.com/repository/maven-snapshots/") }
}
```

### Model
Define events for your business domain.
You can read more about domain and integration events [here](https://docs.microsoft.com/en-us/dotnet/architecture/microservices/microservice-ddd-cqrs-patterns/domain-events-design-implementation). 
```kotlin
sealed class WalletEvent : ModelEvent<Wallet.Id> {

    override val modelName = "Wallet"

    data class Created(
        override val modelId: Wallet.Id,
        val currency: Currency,
        val amount: ULong,
        val expireAt: Instant,
    ) : WalletEvent(), ModelCreatedEvent<Wallet.Id> {
        override fun integrationEvent() = buildJsonObject {
            put("currency", currency.currencyCode)
            put("amount", amount.toLong())
            put("expireAt", expireAt.epochSecond)
        }
    }

    data class Deposit(
        override val modelId: Wallet.Id,
        val walletAmount: ULong,
        val depositAmount: ULong,
    ) : WalletEvent(), ModelCreatedEvent<Wallet.Id> {
        override fun integrationEvent() = buildJsonObject {
            put("walletAmount", walletAmount.toLong())
            put("depositAmount", depositAmount.toLong())
        }
    }
}
```

Define a model and methods that change its state.
On any modification we should raise a corresponding event.
```kotlin
class Wallet(
    id: Id,
    val currency: Currency,
    val amount: ULong,
    val expireAt: Instant,
    modelState: ModelState<Id, WalletEvent>,
) : Model<Wallet.Id, WalletEvent>(id, modelState) {

    data class Id(override val id: UUID) : ModelId<UUID>

    fun deposit(toDeposit: ULong) = Wallet(
        amount = amount - toDeposit,
        currency = currency,
        id = id(),
        expireAt = expireAt,
        modelState = modelState()
            .raiseEvent(WalletEvent.Deposit(id(), amount, toDeposit))
    )
}
```

### Aggregate
When a model is an aggregate root that owns child models or entities, extend `Aggregate` instead of `Model`. What it owns is carried by the aggregate and persisted with it in the same transaction.

```kotlin
class Invoice(
    id: Id,
    val state: State,
    val totalAmount: Money,
    val lineItems: List<LineItem>,
    modelState: ModelState<Id, Event>,
) : Aggregate<Invoice.Id, Event>(id, modelState, lineItems, listOf()) {

    data class Id(override val id: UUID) : ModelId<UUID>

    fun addLineItem(lineItem: LineItem): Invoice = copy(
        totalAmount = totalAmount + lineItem.amount,
        lineItems = lineItems + lineItem,
        modelState = raiseEvent(LineItemAdded(id(), lineItem.id(), lineItem.amount)),
    )
}
```

The third parameter to `Aggregate` is the list of owned child models, the fourth the owned entities (see [Owned entities](#owned-entities)). Neither has a default: a list the aggregate does not pass is never written. When you `add` or `update` an aggregate through a unit of work, Eva automatically flattens owned children into separate `add`/`update` changes -- new children are inserted, dirty children are updated, and unchanged children are skipped.

Aggregate repositories extend `JooqAggregateRepository` and implement a three-argument `fromRecord`:
```kotlin
class InvoiceRepository(
    queryExecutor: QueryExecutor,
    dslContext: DSLContext,
) : JooqAggregateRepository<UUID, Invoice.Id, Invoice, Event, InvoiceRecord>(
    queryExecutor = queryExecutor,
    dslContext = dslContext,
    table = INVOICE,
    ownedModelSpecs = listOf(lineItemSpec),
) {
    override fun toRecord(model: Invoice) = InvoiceRecord().apply { ... }

    override fun fromRecord(
        record: InvoiceRecord,
        modelState: PersistentState<Invoice.Id, Event>,
        owned: Owned,
    ) = Invoice(
        id = Invoice.Id(record.id),
        lineItems = owned.models.filterIsInstance<LineItem>(),
        modelState = modelState,
        ...
    )
}
```

The `ownedModelSpecs` parameter defines how to load children when reading aggregates from the database. Each `OwnedModelSpec` loads children for a batch of parent aggregates. A read calls `fromRecord` twice for each record: first with an `Owned` that holds no models and empty entities, to learn the aggregate's id, then with what was loaded for it.

An aggregate always loads what it owns: every read of the root loads its owned rows, and there is no root-only read. Give a root only what its invariants need, and read root-only data through a model of its own. A read by a condition selects the ids, then calls `list(ids)`.

#### Owned entities
An aggregate can own entities: rows with no id and no lifecycle of their own, such as the members of a group. An owned entity extends `OwnedEntity`, which names its owner and its key:

```kotlin
data class Member(
    val groupId: Group.Id,
    val userId: UUID,
    val role: Role,
) : OwnedEntity<Group.Id, Member.Key>() {

    override fun ownerId() = groupId

    override fun key() = Key(groupId, userId)

    data class Key(val groupId: Group.Id, val userId: UUID) : EntityKey<Member>
}
```

The aggregate holds one `OwnedEntities` per entity class and passes it to `Aggregate`. A mutator copies the holder like any other field, and raises an event, as for any other write to the root:

```kotlin
class Group(
    id: Id,
    val name: String,
    val members: OwnedEntities<Member, Member.Key>,
    modelState: ModelState<Id, Event>,
) : Aggregate<Group.Id, Event>(id, modelState, listOf(), listOf(members)) {

    context(_: Witness<Id>)
    fun join(userId: UUID, role: Role) = Group(
        id(), name, members + Member(id(), userId, role), raise(MemberJoined(id(), userId, role)),
    )

    context(_: Witness<Id>)
    fun leave(userId: UUID) = Group(
        id(), name, members - Member.Key(id(), userId), raise(MemberLeft(id(), userId)),
    )
}
```

`members[key]` and `key in members` read the holder, `members + member` adds a member or replaces the one held under its key, and `members - key` removes one. A new root starts from `OwnedEntities.none()`. A stored root holds what its repository loaded, and the holder keeps that as well: when the root is added or updated, eva writes what changed since, keyed by the entity's key. A removed key is deleted, a key whose entity changed is updated, a new key is inserted, and a key removed and held again is one update, or nothing when the entity is equal. Units of work stay as they are: `update(group) { join(userId, role) }` writes the root and the member in one transaction.

`Aggregate` refuses, when it is built:
- a new root that holds entities loaded for a stored one, and a stored root that holds a holder its repository did not load;
- a stored root that raised no event and holds entities other than those it was loaded with. The mutator that changes the entities raises an event, so the root is written and its version is checked: two units of work that change one root's entities conflict with `StaleRecordException`, and the retry reads the root and its entities again. A guarded unit of work whose decision depends on the entities and that changes none of them can `touch` the root;
- an entity whose `ownerId()` is not the root's id, and two holders of one entity class.

The repository of an owned entity extends `JooqOwnedEntityRepository`. It finds a row by the key alone: its `entityCondition` is `keyCondition` over `key()`. So the key names exactly one row of the table, and includes the owner's id; a delete that removes more than one row fails, and its transaction rolls back. A delete that matches no row is accepted, as when a cascade from another owned table of the root removed the row first. The aggregate repository loads the entities through an `OwnedEntitySpec`, which names that repository and the column that holds the owner's id. `fromRecord` takes them from `owned.entities()`:

```kotlin
class MemberRepository(
    queryExecutor: QueryExecutor,
    dslContext: DSLContext,
) : JooqOwnedEntityRepository<Member, Member.Key, MemberRecord>(queryExecutor, dslContext, MEMBER, Member::class) {

    override fun toRecord(entity: Member) = MemberRecord(entity.groupId.id, entity.userId, entity.role.name)

    override fun fromRecord(record: MemberRecord) =
        Member(Group.Id(record.groupId), record.userId, Role.valueOf(record.role))

    override fun keyCondition(key: Member.Key): Condition =
        MEMBER.GROUP_ID.eq(key.groupId.id).and(MEMBER.USER_ID.eq(key.userId))
}

class GroupRepository(
    queryExecutor: QueryExecutor,
    dslContext: DSLContext,
    memberRepository: MemberRepository,
) : JooqAggregateRepository<UUID, Group.Id, Group, Event, GroupRecord>(
    queryExecutor = queryExecutor,
    dslContext = dslContext,
    table = GROUP,
    ownedEntitySpecs = listOf(OwnedEntitySpec(memberRepository, MEMBER.GROUP_ID)),
) {
    override fun toRecord(model: Group) = GroupRecord().apply { ... }

    override fun fromRecord(record: GroupRecord, modelState: PersistentState<Group.Id, Event>, owned: Owned) =
        Group(Group.Id(record.id), record.name, owned.entities(), modelState)
}
```

Register the entity repository as any other: `EntityRepos(Member::class hasEntityRepo memberRepository)`. `EntityRepos` refuses an owned entity class registered with a repository that is not its `JooqOwnedEntityRepository`.

What eva does for you:
- **Loading.** One select per `OwnedEntitySpec` loads the entities of every root a `find` or `list` reads, after the root select and with the aggregate repository's executor, with no limit. A read fails when `fromRecord` does not pass the holder `owned.entities()` returned, when a loaded row belongs to a root the read did not ask for, and when two rows of one root share a key. A spec loads its rows on every read; nothing is cached.
- **Writing.** The unit of work writes the owned entities; the aggregate repository's `add` and `update` write the root only. They return the root with its holders as the unit of work writes them, so a later write of that root writes no entity it did not change. A write fails when the aggregate holds entities of a class no `OwnedEntitySpec` loads, since no read of it would succeed. eva-test's `WritableModelRepository` refuses an aggregate whose entities carry changes. To seed a root with entities in a repository or functional spec, write it through a unit of work, or write the bare root with `WritableModelRepository` and its rows with `WritableEntityRepository.add`. The entity changes are written after the model changes, in the order the roots were registered: every delete, then every update, then every insert, then the entity changes the unit of work registered itself. A key or a unique value one root frees can then be taken by itself or another root in the same write.
- **Refusals.** A change block refuses to `add`, `update` or `delete` an owned entity on its own, by instance or by key: change it through its aggregate. A unit of work that adds or updates an aggregate that owns entities needs `PersistOrder.Registration` or a `PersistOrder.Custom`; `PersistOrder.Unspecified` batches entity writes by class and kind and may run them in parallel, so it is refused, for the unit whose order writes the root. Under composition that is the order of the top unit; in a chain, each unit's own order over the roots it wrote.
- **Composition and chains.** A composed child that extends the instance its parent changed adds to the parent's change. A child that changes the entities of that instance without raising an event fails with "changed the entities it owns on top of the existing change without raising an event". A child that reads the root again fails as for any other model. In a chain, a guarded root one unit changed is locked for the later units.

In a unit spec, build a stored aggregate with entities from `loadedOwnedEntities(...)` in the eva-domain test fixtures: it gives the holder a repository would load.

What eva cannot do for you:
- **An owned table holds one entity class.** A second class on it, or a direct call on its repository, bypasses the root.
- **Read an aggregate you are going to change inside the unit of work**, in the params lambda or in `tryPerform`, which read from the primary. A `ModelParam` built with `modelParam(model, queries)` from a read outside the unit of work holds that read on the first attempt, and a root read from a replica pool outside a unit of work can pair with older owned rows. Read it inside, or pass `idModelParam(id, queries)`.
- **An owned row's own constraint.** Entity inserts are not mapped to a model exception, so a unique or foreign key violation on an owned row surfaces as the driver's exception and is not retried.

### Entity
While Models are the primary building blocks for your domain, sometimes you need simpler data structures that don't require full lifecycle management. Entities serve this purpose.

```kotlin
data class Tag(
    val subjectId: UUID,
    val name: String,
    val value: String,
) : DeletableEntity()
```

Entities can be added, updated and deleted within the same Unit of Work as Models:
```kotlin
override suspend fun tryPerform(principal: ServicePrincipal, params: Params): Changes<Unit> {
    return changes {
        update(department.addEmployee(employee))
        add(Tag(department.id().id, "employee-added", employee.id().toString()))
        update(Tag(department.id().id, "last-modified", clock.instant().toString()))
        delete(Tag(department.id().id, "vacant", "true"))
    }
}
```

Entity repositories extend `JooqBaseEntityRepository`, `JooqUpdatableEntityRepository` or `JooqDeletableEntityRepository`:
```kotlin
class TagRepository(
    queryExecutor: QueryExecutor,
    dslContext: DSLContext,
) : JooqDeletableEntityRepository<Tag, TagRecord>(queryExecutor, dslContext, TAG) {
    
    override fun toRecord(entity: Tag): TagRecord = TagRecord().apply {
        subjectId = entity.subjectId
        name = entity.name
        value = entity.value
    }

    override fun fromRecord(record: TagRecord): Tag = Tag(
        subjectId = record.subjectId,
        name = record.name,
        value = record.value,
    )

    override fun entityCondition(entity: Tag): Condition =
        TAG.SUBJECT_ID.eq(entity.subjectId)
            .and(TAG.NAME.eq(entity.name))
}
```

Configure entity repositories alongside model repositories:
```kotlin
val persisting = Persisting(
    transactionManager = transactionManager,
    modelRepos = ModelRepos(Wallet::class hasRepo walletRepo),
    entityRepos = EntityRepos(Tag::class hasEntityRepo tagRepo),
    eventRepository = eventRepository,
    paramsSerializer = KotlinxParamsSerializer(),
)
```

### Unit of work
We need a *queries* interface so we can query our existing models
```kotlin
interface WalletQueries {
    suspend fun find(id: Wallet.Id): Wallet?
}
```
Now we can write our first unit of work.
In our framework, a unit of work stands for a command in the CQRS pattern.
You can read more about CQRS [here](https://docs.microsoft.com/en-us/azure/architecture/patterns/cqrs) and [here](https://martinfowler.com/bliki/CQRS.html).
A unit of work is a transactional operation.
Here the unit of work either returns an existing wallet by id or creates a new one and returns it.

```kotlin
class CreateWalletUow(
    private val queries: WalletQueries,
    executionContext: ExecutionContext,
) : UnitOfWork<ServicePrincipal, Params, Wallet>(executionContext) {

    @Serializable
    data class Params(val id: String, val currency: String) : UowParams<Params>

    override suspend fun tryPerform(principal: ServicePrincipal, params: Params): Changes<Wallet> {
        val walletId = Wallet.Id(UUID.fromString(params.id))
        val wallet = queries.find(walletId)

        return if (wallet != null) {
            noChanges(wallet)
        } else {
            val amount = ULong.MIN_VALUE
            val currency = Currency.getInstance(params.currency)
            val expireAt = clock.instant().plus(timeToExpire)
            val newWallet = Wallet(
                id = walletId,
                currency = currency,
                amount = amount,
                expireAt = expireAt,
                modelState = newState(WalletEvent.Created(walletId, currency, amount, expireAt)),
            )
            changes {
                add(newWallet)
            }
        }
    }

    companion object {
        private val timeToExpire = Duration.ofDays(600)
    }
}
```
Here `UowParams` is `com.razz.eva.uow.params.kotlinx.UowParams` - see [Params Serialization](#params-serialization) for details on wiring up serialization.

In this example we return `noChanges` in case a model with this id already exists, otherwise we create a new model and using `ChangesDsl` we **add** it.


You can also update your models within a unit of work:
```kotlin
    changes {
        update(wallet.deposit(amount))    
    }
```
By default, **update** allows passing a model with no changes (the model was not updated after calling *deposit()*).
Sometimes this can lead to inconsistency in your domain logic - you expected the model to be changed, but it wasn't.
You can verify that the model was actually changed within the unit of work:
```kotlin
    changes {
        update(wallet.deposit(amount), required = true)    
    }
```

### Repository
To persist our model we need to add a repository for it.
We use [jOOQ](https://www.jooq.org/) to have a type-safe DB querying.
You need to generate jOOQ tables/records based on your DB schema to have a type-safe mapping of your model to DB record.
You can use different Gradle plugins to generate jOOQ tables, e.g. check this [plugin](https://github.com/etiennestuder/gradle-jooq-plugin).

Your generated records should extend [BaseModelRecord](eva-jooq/src/main/kotlin/com/razz/jooq/record/BaseModelRecord.kt).
To achieve it use [jOOQ matcher strategies](https://www.jooq.org/doc/latest/manual/code-generation/codegen-matcherstrategy/).

When you create tables for your models you need to add the following fields to your schema, so we can persist your model properly:
```sql
  record_updated_at         TIMESTAMP      NOT NULL            ,
  record_created_at         TIMESTAMP      NOT NULL            ,
  version                   BIGINT         NOT NULL
```

After you have created the DB schema for your data, we can implement a repository for your model.
```kotlin
class WalletRepository(
    queryExecutor: QueryExecutor,
    dslContext: DSLContext,
) : WalletQueries, JooqBaseModelRepository<UUID, Wallet.Id, Wallet, WalletEvent, WalletRecord>(
    queryExecutor = queryExecutor,
    dslContext = dslContext,
    table = WALLET,
) {
    override fun toRecord(model: Wallet) = WalletRecord().apply {
        currency = model.currency.currencyCode
        amount = model.amount.toLong()
        expireAt = model.expireAt
    }

    override fun fromRecord(
        record: WalletRecord,
        modelState: PersistentState<Wallet.Id, WalletEvent>,
    ) = Wallet(
        id = Wallet.Id(record.id),
        currency = Currency.getInstance(record.currency),
        amount = record.amount.toULong(),
        expireAt = record.expireAt,
        modelState = modelState,
    )
}
```

#### Look up by id
`JooqBaseModelRepository` implements `find(id)` and `list(ids)`. For `get(id)`, extend `LookupQueries` and name the exception for an unknown id:
```kotlin
interface WalletQueries : LookupQueries<Wallet.Id, Wallet> {

    class WalletNotFoundException(id: Wallet.Id) : IllegalStateException("Wallet is not found for ${id.id}")

    override fun notFound(id: Wallet.Id): RuntimeException = WalletNotFoundException(id)
}
```
The repository then needs no lookup code. Do not override `get` in such an interface: Kotlin renames a function that takes a value class id, so a mock that stubs it misses the calls eva makes through `Queries`.

### Configure it
We have unit of work and repository, so we can set up everything together.
In this example we are going to use JDBC implementation for our transactional manager.
```kotlin
class WalletModule(databaseConfig: DatabaseConfig) {

    /**
     * Query executor definition
     */
    val primaryMaxPoolSize = databaseConfig.maxPoolSize.value() // in this example primary and replica have the same size
    val replicaMaxPoolSize = databaseConfig.maxPoolSize.value()

    // dispatcher must have at least primary+replica number of threads, otherwise it will cause deadlocks
    val dispatcher = newFixedThreadPool(primaryMaxPoolSize + replicaMaxPoolSize).asCoroutineDispatcher()
    val transactionManager = JdbcTransactionManager(
        primaryProvider = DataSourceConnectionProvider(
            pool = dataSource(databaseConfig, isPrimary = true),
            blockingJdbcContext = dispatcher,
            poolMaxSize = primaryMaxPoolSize
        ),
        replicaProvider = DataSourceConnectionProvider(
            pool = dataSource(databaseConfig, isPrimary = false),
            blockingJdbcContext = dispatcher,
            poolMaxSize = replicaMaxPoolSize
        ),
        blockingJdbcContext = dispatcher,
    )
    val queryExecutor = JdbcQueryExecutor(transactionManager)
    val dslContext: DSLContext = DSL.using(
        POSTGRES,
        Settings().withRenderNamedParamPrefix("$").withParamType(ParamType.NAMED),
    )

    /**
     * Persisting definition
     */
    val walletRepo = WalletRepository(queryExecutor, dslContext)
    val persisting = Persisting(
        transactionManager = transactionManager,
        modelRepos = ModelRepos(Wallet::class hasRepo walletRepo),
        entityRepos = EntityRepos(),
        eventRepository = JooqEventRepository(queryExecutor, dslContext, noop()),
        paramsSerializer = KotlinxParamsSerializer(),
    )

    /**
     * Unit of work executor definition
     */
    val clock = Clock.tickMillis(UTC)
    val uowx: UnitOfWorkExecutor = UnitOfWorkExecutor(
        persisting = persisting,
        openTelemetry = noop(),
        clock = clock,
        factories = listOf(
            CreateWalletUow::class withFactory { executionContext -> CreateWalletUow(walletRepo, executionContext) },
        ),
    )
}
```

### Run it!
> Please don't forget to create tables for your models and table for storing events.
You can find the script to create the events table [here](eva-events-db-schema/src/main/resources/com/razz/eva/events/db)

```kotlin
    val module = WalletModule(config)
    val principal = ServicePrincipal(Principal.Id("eva-id"), Principal.Name("eva"))
    
    val createdWallet = module.uowx.execute(CreateWalletUow::class, principal) {
        CreateWalletUow.Params(
            id = "45dfd599-4d62-47f1-8e47-a779df4f6bbc",
            currency = "USD",
        )
    }
```

## Design Philosophy

### Model vs Entity: When to Use Which

Eva provides two fundamental building blocks for your domain: **Models** and **Entities**. Understanding when to use each is crucial for clean domain design.

#### Use Model when:
- The object has a **distinct identity** that persists over time (e.g., User, Order, Wallet)
- You need to track **state changes** and emit **domain events**
- The object has a **lifecycle** with meaningful state transitions

#### Use Aggregate when:
- The object is an **aggregate root** in DDD terms
- It **owns child models or entities** that should be persisted alongside it (e.g., Invoice with LineItems, a group with its members)
- Children are loaded together with the parent and don't exist independently

#### Use Entity when:
- The object's identity is defined by its **content/attributes** rather than a separate Id
- You need simple **add/update/delete** operations without lifecycle management
- The object represents **supplementary data** like tags, labels, allocations, or mappings
- No domain events need to be emitted for changes
- The object is essentially a **value object that needs persistence**
- When a root's invariant spans such rows, let the root own them as an `OwnedEntity` (see [Owned entities](#owned-entities)): the root's version and events then cover them

#### Key Differences

| Aspect | Model | Aggregate | Entity |
|--------|-------|-----------|--------|
| Identity | Explicit ID field (`ModelId`) | Explicit ID field (`ModelId`) | Implicit, defined by content |
| Versioning | Yes (optimistic locking) | Yes (optimistic locking) | No |
| Events | Emits `ModelEvent` on state changes | Emits `ModelEvent` on state changes | No events |
| Owned children | No | Yes: models via `ownedModels`, entities via `OwnedEntities` | No |
| Operations | `add`, `update`, `notChanged` | `add`, `update`, `notChanged` | `add`, `update`, `delete` |
| Typical use | Core domain objects | Aggregate roots with children | Tags, labels, mappings |

#### Example Decision

Consider a `Department` with employees and tags:

```kotlin
// Aggregate: Aggregate root that owns child Employee models
class Department(
    id: Id,
    val name: String,
    val headcount: Int,
    val employees: List<Employee>,
    modelState: ModelState<Id, DepartmentEvent>,
) : Aggregate<Department.Id, DepartmentEvent>(id, modelState, employees) {

    fun addEmployee(employee: Employee) = Department(
        id = id(), name = name, headcount = headcount + 1,
        employees = employees + employee,
        modelState = raiseEvent(EmployeeAdded(id(), employee.id(), headcount + 1)),
    )
}

// Model: Has identity, lifecycle, emits events, but no children
class Employee(
    id: Id,
    val name: String,
    modelState: ModelState<Id, EmployeeEvent>,
) : Model<Employee.Id, EmployeeEvent>(id, modelState)

// Entity: Identity is (subjectId + name), no lifecycle, no events
data class Tag(
    val subjectId: UUID,
    val name: String,
    val value: String,
) : DeletableEntity()
```

The `Department` is an Aggregate because it's an aggregate root that owns child `Employee` models. The `Employee` is a Model because it has identity and lifecycle but doesn't own children. The `Tag` is an Entity because it's supplementary data whose identity is fully determined by its attributes.

### Implementation Details

#### Type Hierarchy
Models and Entities have **independent type hierarchies**. Both `Model` and `Entity` are abstract classes, which prevents a class from extending both:

```
Model<ID, E> (abstract class)
  ├── Aggregate<ID, E> (abstract class) -- owns child models
  └── Your domain models

Entity (abstract class)
  └── CreatableEntity (abstract class)
        └── UpdatableEntity (abstract class)
              └── DeletableEntity (abstract class)
                    └── Your deletable entities
```

#### Entity Classes
- `CreatableEntity`: Can be added via `add()` in ChangesDsl
- `UpdatableEntity`: Extends `CreatableEntity`, can also be updated via `update()` in ChangesDsl
- `DeletableEntity`: Extends `UpdatableEntity`, can also be deleted via `delete()` in ChangesDsl

Use `CreatableEntity` for append-only data (audit logs, historical records). Use `UpdatableEntity` when entity fields can change. Use `DeletableEntity` when entities can be removed.

#### Repository Pattern
Entity repositories follow the same pattern as Model repositories but without versioning:

```kotlin
// For entities that can only be added
interface EntityRepository<E : CreatableEntity> {
    suspend fun add(context: TransactionalContext, entity: E): E
    suspend fun add(context: TransactionalContext, entities: List<E>): List<E>
}

// For entities that can be added and updated
interface UpdatableEntityRepository<E : UpdatableEntity> : EntityRepository<E> {
    suspend fun update(context: TransactionalContext, entity: E): E
    suspend fun update(context: TransactionalContext, entities: List<E>): List<E>
}

// For entities that can be added, updated and deleted
interface DeletableEntityRepository<E : DeletableEntity> : UpdatableEntityRepository<E> {
    suspend fun delete(context: TransactionalContext, entity: E): Boolean
    suspend fun delete(context: TransactionalContext, entities: List<E>): Int
}
```

#### Database Schema
Entity tables don't require `version` column but still need timestamp tracking:
```sql
CREATE TABLE tag (
    subject_id      UUID        NOT NULL,
    name            VARCHAR     NOT NULL,
    value           VARCHAR     NOT NULL,
    record_created_at TIMESTAMP NOT NULL,
    record_updated_at TIMESTAMP NOT NULL,
    PRIMARY KEY (subject_id, name)
);
```

#### Transactional Consistency
Models and Entities are persisted in the **same transaction**, ensuring consistency:

```kotlin
changes {
    update(department.addEmployee(employee))      // Model update
    add(Tag.tag(department.id().id, "new-hire", employee.name))  // Entity add
    update(Tag.tag(department.id().id, "headcount", department.headcount.toString())) // Entity update
    delete(oldTag)                                 // Entity delete
}
// All changes committed atomically
```

## Features

### Params Serialization

Every unit of work declares a `Params` class that gets serialized and stored alongside the event. Eva supports pluggable serialization via the `ParamsSerializer` interface. Two implementations are provided out of the box.

#### Kotlinx Serialization (recommended)

```kotlin
dependencies {
    implementation("team.razz.eva:eva-uow-params-kotlinx:$eva_version")
}
```

Params classes extend `com.razz.eva.uow.params.kotlinx.UowParams` and are annotated with `@Serializable`:
```kotlin
@Serializable
data class Params(val id: String, val currency: String) : UowParams<Params> {
    override fun serialization() = serializer()
}
```

The `serialization()` override is required by the `UowParams` interface - it bridges your params class with the kotlinx serialization `serializer()` generated by the `@Serializable` annotation.

A `ModelParam` field is written as its model's id, with the serializer of the id's run-time class. The model type needs no serializer, so a field such as `val employee: ModelParam<EmployeeId, Employee>` needs no `@Contextual` and no `@file:UseContextualSerialization`, and a `ModelParam<*, *>` field works too. eva finds the id's serializer when it writes the params, inside the write transaction, so an id class without one fails the write, or the compile under the params compiler plugin (see below). A serializer chosen for the id type at the field is not used: an annotation on the id type argument, a sealed or interface id type, and a contextual registration for an id class that has its own serializer. Put a redacting serializer on the id class itself, or wrap the field in a redacting serializer.

Optionally, you can apply the `eva-uow-params-kotlinx-compiler` K2 compiler plugin to auto-generate this override, so you can omit it:
```kotlin
// build.gradle.kts
apply<EvaUowParamsKotlinxCompilerPlugin>()
```
```kotlin
// now the override is generated automatically
@Serializable
data class Params(val id: String, val currency: String) : UowParams<Params>
```

Wire the serializer when constructing `Persisting`:
```kotlin
val persisting = Persisting(
    // ...
    paramsSerializer = KotlinxParamsSerializer(),
)
```

> **IntelliJ IDEA note:** IDEA K2 mode only loads bundled compiler plugins by default, so it may show
> "does not implement abstract member `serialization()`" errors even though the build succeeds.
> To fix this, open **Help -> Find Action -> Registry** and set
> `kotlin.k2.only.bundled.compiler.plugins.enabled` to `false`, then re-sync the Gradle project.

The plugin also checks each `ModelParam` field of a `@Serializable` class at compile time, where eva's lookup at write time would fail or would not write the id as declared. It refuses:

- an id class without a serializer, unless the id type argument or the file marks it `@Contextual` for a serializer the format registers;
- a serializer chosen for the id at the field or in the file: `@Serializable(with = ...)` or `@Polymorphic` on the id type argument, a `@file:UseSerializers` serializer for the id class, or `@Contextual` (on the type argument or in `@file:UseContextualSerialization`) for an id class that has its own serializer;
- an id type that is not a final, non-generic class (an interface, a sealed, abstract, open or generic class), since eva writes the id by its run-time class.

A field, a type or a class that names its own serializer, or a type a `@file:UseSerializers` serializer writes, is not checked, since that serializer writes it. An id that is a star projection (`ModelParam<*, *>`) or a type parameter is not checked either: eva writes it by its run-time class, and an id class without a serializer fails the write. In IDEA, these errors show only when the IDE loads the plugin (see the note above).

#### Jackson

```kotlin
dependencies {
    implementation("team.razz.eva:eva-uow-params-jackson:$eva_version")
}
```

Params classes extend the base `com.razz.eva.uow.UowParams` directly - no annotations or compiler plugins needed:
```kotlin
data class Params(val walletId: String, val amount: Long) : UowParams<Params>
```

Wire the serializer:
```kotlin
val persisting = Persisting(
    // ...
    paramsSerializer = JacksonParamsSerializer(), // uses jacksonObjectMapper() by default
)
```

You can pass a custom `ObjectMapper` if needed:
```kotlin
val persisting = Persisting(
    // ...
    paramsSerializer = JacksonParamsSerializer(myObjectMapper),
)
```

### Which unit of work base

| Base | Change block | Runs children with `execute` | Runs as a child |
|---|---|---|---|
| `com.razz.eva.uow.UnitOfWork` (plain) | the plain `ChangesDsl`; `update(model)` of an unchanged model registers it as unchanged | no | no |
| `com.razz.eva.uow.composable.UnitOfWork` | the composable `ChangesDsl` | yes | yes, it implements `ComposableUow` |
| `com.razz.eva.uow.WrappingUnitOfWork` | the family's own DSL, wrapped around the composable `ChangesDsl` | yes, if the family's DSL offers `execute` | only if the family implements `ComposableUow`; never if it implements `NotComposableUow` |
| `com.razz.eva.uow.guarded.GuardedUnitOfWork` | `GuardedChangesDsl`, a wrapping family's DSL: a guarded model is written only through a `Proven` field (see [Guarded unit of work](#guarded-unit-of-work)) | yes; a child may not register a guarded model | never: it implements `NotComposableUow` |

A parent is a composable unit of work or a wrapping family; a child is any unit of work that implements `ComposableUow`. A child's `Configuration` and `onFailure` are not used under a parent: the parent's run decides retries and failure. The exception is the child's `persistOrder` (see [Write order](#write-order)): a `PersistOrder.Custom` carries up, so the parent writes the rows of the whole tree in it, its own and its other children's included. A child in `Registration` or `Unspecified` leaves the parent's order as it is. A composition whose units carry two different custom orders, or a custom order under an `Unspecified` parent, is refused before anything is written. A child stubbed with `stubChanges` carries no order up.

A family with a change block of its own extends `WrappingUnitOfWork`. `wrap` gets the composable `ChangesDsl` of each block and returns the family's own DSL, whose operations call the operations of that DSL (`add`, `update`, `notChanged`, the entity operations, `roundtrip`, `execute`), so they get eva's checks. The units of work keep writing `= changes { ... }`. `finish` runs after the block returns and before its changes are built; throw from it to refuse the block, and nothing is written. Declare both final in the family, because a plain override stays open to its units of work. The wrapped DSL is the composable one: its `update(model)` fails for a model with no change, where the plain DSL registered it as unchanged. A family DSL that kept that behaviour calls `notChanged` for a clean model.

```kotlin
abstract class CustomUnitOfWork<PRINCIPAL, PARAMS, RESULT>(
    executionContext: ExecutionContext,
) : WrappingUnitOfWork<PRINCIPAL, PARAMS, RESULT, CustomChangesDsl>(executionContext)
    where PRINCIPAL : Principal<*>, PARAMS : UowParams<PARAMS>, RESULT : Any {

    // optional: only this family's changes { } can produce the result; noChanges() no longer compiles
    abstract override suspend fun tryPerform(principal: PRINCIPAL, params: PARAMS): Block

    final override fun wrap(dsl: ChangesDsl) = CustomChangesDsl(dsl)
}
```

Both examples are in eva-examples: `changes/uow` returns `Block`, `composition/uow` implements `ComposableUow` and runs as a child.

### Composable Unit of Work

When a business operation spans multiple bounded contexts, you can compose units of work together. A parent UoW orchestrates child UoWs, and all changes are collected into a single transaction.

Extend `com.razz.eva.uow.composable.UnitOfWork` instead of the regular `UnitOfWork` and use the `execute` function to invoke child UoWs:

```kotlin
class CheckoutUow(
    private val cartQueries: (Cart.Id) -> Cart,
    private val accountQueries: (Account.Id) -> Account,
    private val inventoryQueries: (Inventory.Id) -> Inventory,
    executionContext: ExecutionContext,
) : UnitOfWork<ServicePrincipal, Params, Cart.Id>(executionContext) {

    @Serializable
    data class Params(
        val cartId: Cart.Id,
        val accountId: Account.Id,
        val inventoryId: Inventory.Id,
    ) : UowParams<Params>

    override suspend fun tryPerform(principal: ServicePrincipal, params: Params) = changes {
        val cart = cartQueries(params.cartId)
        var totalAmount = 0L
        cart.items.forEach { item -> totalAmount += item.price }

        val accountId = execute({ DebitAccountUow(accountQueries, it) }, principal) {
            DebitAccountUow.Params(params.accountId, totalAmount)
        }
        execute({ ReduceInventoryUow(inventoryQueries, it) }, principal) {
            ReduceInventoryUow.Params(params.inventoryId, items)
        }
        update(cart.checkout(accountId)).id()
    }
}
```

The `execute` function takes a UoW factory, a principal, and params. Child UoWs inherit accumulated changes from the parent, and their changes are merged back. All changes from parent and child UoWs are persisted in a single transaction.

A child implements `ComposableUow`: `composable.UnitOfWork` does, and a family on `WrappingUnitOfWork` opts in. Construct the child with the `ExecutionContext` handed to the factory: a child that registers anything must start from its parent's changes, or `execute` fails loudly. The parent takes in what the child registered, and an aggregate's owned models are listed once, by the block that persists the changes, as in a single block. In tests, build a stubbed child's return value with `stubChanges(result, ...)`; its claims merge without demoting the parent's changes. `stubChanges` is gated by `@TestDoubleApi` (opt-in from test sources only) and the executor refuses it as a real UoW's outcome:

```kotlin
class DebitAccountUow(
    private val accountQueries: (Account.Id) -> Account,
    executionContext: ExecutionContext,
) : UnitOfWork<ServicePrincipal, Params, Account.Id>(executionContext) {

    @Serializable
    data class Params(
        val accountId: Account.Id,
        val amount: Long,
    ) : UowParams<Params>

    override suspend fun tryPerform(principal: ServicePrincipal, params: Params) = changes {
        val account = accountQueries(params.accountId)
        update(account.debit(params.amount)).id()
    }
}
```

#### Witnessed mutations: `update(model) { }` and `add { }`

`changes { }` persists only what was handed to `add` / `update` / `notChanged`. A block that mutates a model and forgets to register it drops the write on the floor and reports success. The guard for that lives on the model side: a mutator built on `raise` instead of `raiseEvent`, and a factory built on `created` instead of `newState`, declare a `Witness` context parameter that the registration lambdas supply. Such a mutator or factory is callable only where a witness for its id type is in scope, so calling one outside a registration does not compile.

```kotlin
    // the model: one line per migrated mutator or factory
    context(_: Witness<EmployeeId>)
    fun changeDepartment(newDepartment: Department<*>): Employee = Employee(
        ...,
        raise(DepartmentChanged(id(), departmentId, newDepartment.id())),
    )

    // the block: the registration is the scope the mutation runs in
    changes {
        update(employee) { changeDepartment(department) }               // Employee
        update(invoice) { cycleId?.let { updateCycleId(it) } ?: this }   // declined: registered unchanged
        update(filled) { score(check, principal) }                       // a transition, typed as ScoredKyb
        add { newOrder(customer, clock.instant()) }                      // created and added
    }

    changes {
        val moved = employee.changeDepartment(department)              // does not compile: no Witness in context
        notChanged(employee)
    }
```

The eva-test spec bases (`UowShouldSpec`, `UowBehaviorSpec`, `RepositorySpec`, `RepositoryShouldSpec`, `SagaShouldSpec`, `SagaBehaviorSpec`) run the spec body with a witness for every id type, so a test in such a spec calls a witnessed mutator or factory directly. Below language version 2.4, a spec on these bases needs `-Xcontext-parameters` only once it calls one.

An app's own spec base supplies the witness the same way, with eva-test's `WitnessedBody` and `runWitnessed`:

```kotlin
abstract class AppSpec(body: WitnessedBody<AppSpec>) : ShouldSpec() {
    init { runWitnessed(body) }
}
```

A base built on that one passes its body up with an unchecked cast, `AppSpec(body as WitnessedBody<AppSpec>)` under `@Suppress("UNCHECKED_CAST")`, as it does with a plain receiver lambda: the receiver is the subclass at run time.

Other tests use `mutating { }` from the eva-domain test-fixtures artifact. A fixtures object can extend `WitnessedFixtures` from the same artifact instead (`object EmployeeFixtures : WitnessedFixtures()`): the object is itself a witness for every id type, so its members call witnessed mutators and factories directly. Migration is one mutator at a time: `raiseEvent` and `newState` stay for the rest, and a model with both kinds compiles. Below language version 2.4, a build that declares a witnessed mutator or calls `update(model) { }` or `add { }` needs `-Xcontext-parameters`; a build that uses only the bare `add(model)` / `update(model)` does not. From language version 2.4 on, drop the flag: the compiler warns that it is redundant, and `allWarningsAsErrors` turns that into an error. detekt 1.23 reports a false `SpacingAroundColon` on every `context(_: Witness<...>)` line that a declaration-level `@Suppress` does not reach; suppress it per file with `@file:Suppress("SpacingAroundColon")`.

The guard stops a mutation from being forgotten, not from being smuggled out on purpose. Its limits:

- **Per id type, not per instance.** Inside `update(a) { }` another model of the same type can be mutated, or created by a witnessed factory, and neither is registered. `add { }` witnesses the created model's type only, inferred from the lambda; under an expected type wider than the model (`val x: Any = add { }`, a parameter typed `Model<*, *>`) it cannot infer, so name the model's type on the receiving value.
- **Aggregates.** `add { }` and `update(root) { }` supply one witness, for the root's id type. Register each witnessed owned child with its own `add { }` or `update(child) { }`, then the root that holds the returned instance. Models persist in registration order by default, so the children go first: that suits a root that already exists, but against a new root with a non-deferrable foreign key a new child fails on its insert, and an existing child moved into it fails on its update. Register the new root first where you can, create new children with `newState` inside the root's factory, or defer the constraint. With `persistOrder = PersistOrder.Unspecified` updates are flushed before inserts, and a `PersistOrder.Custom` writes in the order it sorts (see [Write order](#write-order)). A root factory or mutator that itself calls a witnessed child factory or mutator needs two witnesses at once and cannot be called; keep such children on `newState` / `raiseEvent` for now.
- **Not suspend.** The registration lambdas are plain functions, so a suspend call (a store, a query, a gateway) runs before the block and its result is passed in.
- **Escapes.** The witness is a plain value with an internal constructor. `contextOf<Witness<X>>()` or a closure created inside the lambda carries it out; a nested `update(b) { }` still sees the outer witness; a witness for a supertype id covers its subtypes; Java code, or a Kotlin caller suppressing `INVISIBLE_REFERENCE`, can construct one. Review those the way you would review a reflective write.

Runtime verification backs this up for every family: when the executor has the merged change set, every model reachable from the result through iterables (nested to any depth), maps, arrays, pairs, triples and the models an `Aggregate` owns is checked against it. An unregistered new or dirty model fails the UoW. A model with a registered id must not carry a write of its own: the registered instance passes, and so does an ancestor of it (the clean model the block read, or one whose events the registered instance extends); a sibling mutation of the same read fails, and so does a copy of the registered instance that kept its events while its fields diverged. The executor hands the caller the persisted state for a bare model, a flat collection, or a result built with `roundtrip { }`; inside a pair, map, triple, array or nested collection the caller receives the ancestor as returned, as on 0.40. The same rule decides a `noChanges(result)` in a composed child and an aggregate's owned child whose id is registered on its own, except that an owned instance extending the registered one persists in its place. `verifyInOrder` applies the instance rule to the spec's own change set; the unregistered-model rule runs only at the executor, because a composed child may hand a model back for its parent to register. What remains the author's responsibility: a mutation discarded inside a registration lambda (Kotlin's return value checker in `full` mode, `-Xreturn-value-checker=full`, on the module that declares the mutators, reports it), a model that raises no event (a data-class `copy`), and a model buried in a wrapper the walk cannot see (a data class, a `Sequence`).

#### Upgrading from 0.38

- **0.38.1, 0.38.2** (#311, #312): JDBC query spans are named after the operation and the table; dashboards keyed on the old span names need updating. `QueryTracingListenerProvider`, `OpenTelemetry.databaseSpan`, `tracingDatabaseQueries`, `QueryNaming` and `MAX_STATEMENT_LENGTH` in eva-tracing became internal.
- **0.38.3** (#316): `InstantiationContext.Internal.idModelParam` is an error inside a UoW; build composed params with `constantModelParam` over a model read in the block.
- **0.38.5** (#325): `PersistedLookup` is reified, so `p(x)` on a value of an inferred intersection type needs the type named, `p<Department<*>>(x)`.
- **0.38.5** (#324): a spec's `verify` lambda runs once, and `addsAndReturns` / `updatesAndReturns` assert that the result is the registered model: the same id, with every result event in the change. A spec that returned another model, or a further mutation of the registered one, fails there.
- **0.39.0** (#321): sagas get an observer seam, and a saga whose `onException` returns null restarts, by default, at most twice, 100 ms apart, then rethrows (override `restartAfter` to change that); before, it restarted without limit. Nothing changes for code that does not use `eva-saga`.

- **0.40.0** (#336): `SagaRun` has a private constructor and its `id` / `parentId` became `runId`, `attemptId` and `parentAttemptId`; a restart keeps the run id and gets a new attempt id. Code that built or copied a `SagaRun`, or read `id`, changes; nothing changes for code that does not use `eva-saga`.

#### Upgrading to 0.41: breaking changes

The witness itself is opt-in, but these changes reach every consumer:

- **Custom UoW families.** `BaseUnitOfWork` no longer declares an abstract `changes`, because each family shapes that function itself. A family that declared `final override suspend fun changes` fails to compile with `'changes' overrides nothing`; drop the `override`, keep the body, and keep it `protected`. No single source shape compiles against both 0.40 and 0.41; binaries compiled against 0.40 still link. `ComposableUow` is sealed, so only the bases eva ships can be composed as children.
- **New runtime failures** (`IllegalStateException`, before anything is persisted). Each of these silently dropped a write on 0.40:
  - a result holding a new or dirty model that no `add` / `update` registered, including inside nested collections, maps, arrays, pairs, triples and an aggregate's owned models;
  - a result holding a model that carries a write its registered instance lacks;
  - `noChanges(result)` with a dirty model that is neither registered in the parent's change set nor an ancestor of the registered instance;
  - an `Aggregate` owning an instance that diverges from another instance of the same id in the change set (a registration, a model a composed child flattened, or another aggregate's owned instance), or a changed instance of a model claimed `notChanged`. An owned instance that extends the other one persists in its place, which 0.40 dropped; a model a composed child flattened out of an aggregate, or one an earlier registration of an aggregate owned, stays registered even when the aggregate's later state no longer owns it.
- **Composed children.** `execute` fails with `Composed <child> dropped inherited changes` when a child that made changes was not constructed with the `ExecutionContext` handed to its factory; 0.40 silently replaced the parent's changes with the child's. A test double for a composed child must be built with `stubChanges` (eva-uow test fixtures, `@OptIn(TestDoubleApi::class)`), not a hand-assembled `ChangesAccumulator`, and the executor refuses a stub as a real UoW's outcome.
- **UoW specs.** `verifyInOrder` fails a spec whose result holds a model carrying a write its registered instance lacks, the same rule the executor applies. Two correct shapes fail it: a composed child that claims `notChanged(m)` and hands a mutation of `m` back for its parent to register, and a parent whose stubbed child returns an instance that does not descend from the one the parent registered. A stub claims every model its result reaches as unchanged, an aggregate's owned models included, so a parent that then extends one of those through the aggregate fails flattening in the spec but not in production. Build the stub's result from the parent's instance, register such a child model with its own `update(child) { }`, and verify such a child through its parent. A parent that extends a stub's new model registers it as an add, as production inserts it, so its spec verifies `adds`.
- **A model member named `raise`.** The compiler warns `CONTEXTUAL_OVERLOAD_SHADOWED` on a model that declares or overrides its own `raise`, because `Model.raise` now exists: at language version 2.4 always, below it when `-Xcontext-parameters` is on. Under `allWarningsAsErrors` that is an error. Rename the member, or suppress the warning on the class when the model never calls the witnessed `raise`.

#### Upgrading to 0.42: breaking changes

- **Custom UoW families.** `ChangesAccumulator` is internal, so a family can no longer build its `Changes` itself. A family that extended `BaseUnitOfWork` and filled a `ChangesAccumulator` fails to compile. Extend `WrappingUnitOfWork` instead, as [Which unit of work base](#which-unit-of-work-base) shows. No single source shape compiles against both 0.41 and 0.42, and a custom family compiled against 0.41 fails with `NoSuchMethodError`, so recompile it.
- **`ComposableUow` is an open marker.** Any unit of work can implement it: `composable.UnitOfWork` does, the plain `UnitOfWork` does not. `execute` refuses a child whose block did not start from the parent's changes, so a plain `UnitOfWork` that implements it fails at run time. A family that must never run as a child implements `NotComposableUow`.
- **Composed children.** The failure for a child that was not constructed with the `ExecutionContext` handed to its factory is now `Composed <child> did not start from the changes its parent holds now`; on 0.41 it said `dropped inherited changes`. A parent now takes in what a child registered, not the models the child's aggregates own, so it treats those models as a single block does: it cannot `update` or claim `notChanged` a new model that an aggregate a child added owns, nor claim `notChanged` a stale read of a model a child's aggregate changed. Change such a model through its aggregate. After a child ran, a model that an aggregate no longer owns is not persisted. Two rare orders change. An owned model that the parent registers after the child ran is persisted at the place of the parent's registration, not next to its aggregate, so a row registered in between that references a new owned model is inserted before it. An owned model that moves to a new aggregate is persisted after that aggregate. `stubChanges` is the only way to build a test double's return value: a spec can no longer assemble a `ChangesAccumulator` by hand.
- **`Changes.result()` is gone.** `BaseUnitOfWork` declared a protected `Changes<R>.result()` that no unit of work called. A unit of work that called another one's `tryPerform` to read its result runs it with `execute` and takes the value `execute` returns.
- **Guarded units of work (new).** `com.razz.eva.uow.guarded` adds `GuardedUnitOfWork`, `Proof`, `Proven`, `Guarding`, `Action` and `FailedAttempt`; see [Guarded unit of work](#guarded-unit-of-work). The executor refuses a guarded unit of work that was built with a context other than the one its factory received, and a unit of work that returns the block of a guarded one, so a guarded block is written only when the executor ran its unit of work.
- **Spec runner (new).** The eva-test spec bases run an attempt as the executor does: `factory.firstAttempt(principal) { params }` and `factory.retry(principal) { params }`. eva-test's `UowSpecBase` now declares `executionContext`; a class that implements it directly, not through `UowShouldSpec` or `UowBehaviorSpec`, declares that property. eva-test's `initial(principal)` builds the context of a first attempt for a spec that builds params only.
- **Messages.** The registration failures of a change block ("was already registered", "Failed to merge changes", "No changes to persist", "Attempted to register ...") keep their old first sentence and go on to say what to write. A spec that pins the full old text with `shouldBe` fails; pin the first sentence with `shouldStartWith`.

#### Upgrading to 0.43: breaking changes

- **`Configuration.persistOrder` replaces `supportsOutOfOrderPersisting`.** Delete `supportsOutOfOrderPersisting = false`: `PersistOrder.Registration` is the default and writes as `false` did. Write `supportsOutOfOrderPersisting = true` as `persistOrder = PersistOrder.Unspecified`, which batches as `true` did. The second constructor parameter, the `copy` parameter and `component2()` change type, so a positional `Configuration(retry, true)`, a `copy(supportsOutOfOrderPersisting = ...)` and a destructuring that reads the second component fail to compile. Code compiled against 0.42 that builds a `Configuration(...)` fails with `NoSuchMethodError` (`Configuration.default()` still links), so recompile it. See [Write order](#write-order) for `PersistOrder.Custom`.
- **Smart casts after a witnessed scope.** `update(model) { }` and `add { }` of the composable and the guarded DSL, and both `mutating { }` forms, tell the compiler that they run their lambda exactly once. A `val` can then be assigned inside the lambda and read after it. A `var` assigned inside the lambda is stable after it, so a null check on it now holds for the code that follows: after `x!!`, `checkNotNull(x)` or `requireNotNull(x)`, a later `if (x != null)` warns `Condition is always 'true'` and `when (x) { null -> ... }` warns `Expression under 'when' is never equal to null`. The same holds for another `var` assigned the same value in the scope. Under `allWarningsAsErrors` these warnings are errors: drop the redundant check, or make `x` a `val`. A bare `if (x != null)` right after the scope does not warn.
- **Composition refuses conflicting custom orders.** A composed child's `PersistOrder.Custom` now carries up to its parent. A composition whose units carry two different custom orders, or a custom order under an `Unspecified` parent, fails with `IllegalStateException` before anything is written. Without a `Custom` order nothing changes.
- **`verifyInOrder` checks write order.** A spec of a unit of work whose changes carry a `Custom` order, its own or a composed child's, lists the model changes in write order; the events stay in registration order. A parent's spec over a `stubChanges` double of a `Custom` child sees the parent's own order (registration order, unless the parent has a `Custom` order of its own), because a stub carries no order up.

#### Upgrading to 0.44: breaking changes

- **`Proof<L, M>` replaces `Proof<M>`.** `L` is the type the reload loads and `M` the type the attempts write, so a proof whose check admits only some states can type the model its unit reads; see [Guarded unit of work](#guarded-unit-of-work). Each `Proof<M>` becomes `Proof<M, M>`, and a bound or star projection `Proof<*>` becomes `Proof<*, *>`. `checkAgain(reloaded)` now returns the model the attempt writes: return `reloaded` itself. Returning `target` compiles, and a retry refuses it, because it is another instance than the one eva reloaded, even when the two are equal.
- **A retry refuses a reload with unsaved changes.** `proven(proof) { reload }` refused such a `target` already; a `reload` that returns a model with unsaved changes now fails the retry with `IllegalStateException` before `checkAgain` runs.
- **`proven` infers its type arguments.** It now takes three (`PF`, `L`, `M`), so a call that spells them as `proven<PF, M>(...)` fails to compile with an error that does not say why. Drop the explicit type arguments.
- **The first attempt writes the target `proven` read.** `proven` reads `proof.target` once, checks it and keeps it; a `target` getter is not read again.
- **`Model.id()` is final.** `proven` and a retry's reload compare model ids, so a model cannot answer another id than the one it was built with. A model that overrides `id()` fails to compile: pass the id to the `Model` constructor instead.
- **Recompile every module that declares a proof.** A proof compiled against 0.43 still links against 0.44, and fails on the first retry.

#### Upgrading to 0.46: breaking changes

- **`ModelParam.Serializer` is an object.** A `ModelParam` is written with the serializer of its id's run-time class. For an id class with its own serializer, used through its declared type, that is the JSON 0.45 wrote. The model type argument needs no serializer now, so `@Contextual` on it and `@file:UseContextualSerialization(Model::class)` for it can go; both still compile. Params compiled against 0.45 link against 0.46 and write the same JSON. Code that constructed `ModelParam.Serializer(idSerializer, modelSerializer)` uses `ModelParam.Serializer` itself, and `ModelParam.serializer(idSerializer, modelSerializer)` ignores its arguments.
- **A serializer chosen for the id type at the field is not used.** 0.45 wrote the id with the serializer the field chose: one named on the id type argument (`ModelParam<@Serializable(with = X::class) Id, M>`), the polymorphic serializer of a sealed or interface id type, or a contextual registration for an id class that has its own serializer. 0.46 writes the id with its run-time class's serializer, so such a field changes its JSON, and a redaction done there no longer applies. Redact on the id class itself.
- **The id's serializer is found when the params are written.** An id class without a serializer, a generic id class, or a run-time subclass of an id class without its own serializer used to write or fail at compile time; it now fails the write with `SerializationException`. With the `eva-uow-params-kotlinx-compiler` plugin these fail the compile instead (see [Params Serialization](#params-serialization)), so a module that applies it must drop `@Contextual` on an id type argument whose class has its own serializer, drop `@Serializable(with = ...)` and `@Polymorphic` on an id type argument, drop a `@file:UseContextualSerialization` entry for an id class that has its own serializer and a `@file:UseSerializers` entry for an id class, and declare each id with a final, non-generic class.
- **A `ModelParam` cannot be decoded.** Decoding throws `IllegalStateException`. Before, it gave a param that could only answer its id.
- **The descriptor.** A `ModelParam` field's descriptor is named `com.razz.eva.uow.ModelParam` and has kind `SerialKind.CONTEXTUAL`, where 0.45 gave the id's own descriptor. Code that walks params descriptors sees that element instead of the id's. In JSON, a map keyed by `ModelParam` is written as an array of keys and values under `allowStructuredMapKeys`, and fails without it, where an id written as a string or a number gave an object.

#### Upgrading to 0.47: breaking changes

- **`ModelRepository.touch` is a new abstract member.** The Jooq bases implement it. A repository that implements `ModelRepository` directly, a test double included, adds `touch(context, model)`: return the model as stored after its version moved on by one, or throw `StaleRecordException` if the stored version is not the model's.
- **A proof runs one unit of work in each attempt of its run.** A retry now accepts a proof that no earlier attempt of its run wrapped, and reloads it, where 0.46 refused it with "was not wrapped with proven(...) in the first attempt". A proof wrapped twice in one attempt is refused with a new message: "This proof for ... already runs a unit of work in this attempt". A proof another run used is refused as before, with the same message.
- **An `EventRepository` can get several rows in one transaction.** A chain (`UnitOfWorkExecutor.compose`) writes one `uow_events` row per unit, in its one transaction: `add` is called once per row, in run order, and an `EventPublisher` gets one `publish` per row after the commit. An implementation that expects one `add` per transaction must take several.
- **New in chains, nothing breaks.** `Composed.execute(ChainFailed)` tells a listener which units the failing attempt ran before it rethrows, and `Composing.allOrNothing()` starts a chain whose failures no unit's `onFailure` answers. `execute()` and `compose(...)` behave as before.
- **The params lambda of `execute` runs under the primary connection flag**, as `tryPerform` already did. The lambda cannot suspend, so it cannot read, and nothing it does changes.

#### Upgrading to 0.49: breaking changes

- **`Aggregate` takes four arguments.** `Aggregate(id, modelState, ownedModels, ownedEntities)`, neither list defaulted, so an aggregate that passed two or three arguments fails to compile. Pass `listOf()` for what it does not own: `Aggregate(id, modelState, lineItems, listOf())`.
- **`JooqAggregateRepository.fromRecord` takes an `Owned`.** Its third parameter is `owned: Owned`; read the owned models from `owned.models`. `Owned` has an internal constructor, so a repository can no longer build an aggregate from an owned list it made up: a root-only read by a condition selects the ids, then calls `list(ids)`. A read calls `fromRecord` first with an `Owned` that holds no models and empty entities, so `fromRecord` must accept that.
- **Owned entities (new).** `OwnedEntity`, `OwnedEntities`, `JooqOwnedEntityRepository`, `OwnedEntitySpec` and `Owned`; see [Owned entities](#owned-entities). An owned entity's repository must extend `JooqOwnedEntityRepository`: `EntityRepos` refuses any other, so a test double for an owned class extends or mocks `JooqOwnedEntityRepository`.
- **A unit that adds or updates an aggregate that owns entities needs `PersistOrder.Registration` or a `PersistOrder.Custom`.** In `PersistOrder.Unspecified` it fails with `IllegalStateException` before anything is written, even when it changes no entity. Nothing changes for an aggregate that holds no `OwnedEntities`.
- **Messages.** Updating an aggregate twice in one change set with the same events and other owned entities fails with "changed the entities it owns on top of the existing change without raising an event", where it said "No-op update".

#### Returning persisted models with `roundtrip { }`

When a UoW result is a single model or a collection of models, it is roundtripped through the database for you, so callers receive the flushed (version-bumped) instances. A data class that wraps several models is not roundtripped automatically. Use `roundtrip { p -> ... }` to build such a result: the lookup `p` resolves each model to its persisted instance by id.

```kotlin
class CheckoutUow(
    private val cartQueries: (Cart.Id) -> Cart,
    private val accountQueries: (Account.Id) -> Account,
    executionContext: ExecutionContext,
) : UnitOfWork<ServicePrincipal, Params, CheckoutUow.Result>(executionContext) {

    data class Result(val cart: Cart, val account: Account)

    override suspend fun tryPerform(principal: ServicePrincipal, params: Params) = changes {
        val account = update(accountQueries(params.accountId).debit(totalAmount))
        val cart = update(cartQueries(params.cartId).checkout(account.id()))
        roundtrip { p -> Result(p(cart), p(account)) }
    }
}
```

At top-level execution the builder is rerun over the persisted set, so `Result` carries the flushed models, including ones registered by composed child UoWs. Under composition (a child's result consumed by a parent) the eagerly built in-memory value is returned, since there is no flush yet, so place `roundtrip { }` in the top-level UoW when you need persisted instances.

### Guarded unit of work

A guarded unit of work writes a guarded model only with a proof that the application allowed the write. The application supplies three things:

- **A `Proof<L, M>`** for each kind of write: its record that `principal` may do `action` to `target`, as the target was then. `action` is an `Action`, whose `name` goes to the audit row. eva calls `checkAgain(reloaded)` on a retry, with the model as it is stored now, of the type `L` the reload loads; throw there to refuse, or return `reloaded` itself as an `M`, the type the attempts write. A proof that does not narrow declares one type twice, `Proof<Employee, Employee>`. A subclass narrows `principal` and `action` to the application's own types.
- **One `Guarding`**, which lists the model types that need a proof.
- **The place that issues proofs**: where the application checks permissions. eva never creates a proof, and one proof runs one unit of work.

The params carry each guarded model as a `Proven` field, created in the params lambda with `proven(proof) { reload }`. In the block, `params.x.model()` returns the proof's target on the first attempt, and on a retry the model `reload` returns, after `checkAgain` allowed it. A retry refuses a reload of another id or with unsaved changes, and a `checkAgain` that returns another instance than the one it was given. The block must register each model it read, at the version it read, with `update`, `touch` or `notChanged`. `update` and `touch` write the model at that version, so the write fails if the stored model changed after the proof was issued. `notChanged` records the read and checks no stored version, so a write that changed the model in between goes unnoticed. For a model the decision depends on and does not change, use `touch` (see [Touch](#touch-a-model-the-decision-depends-on)). `update` refuses a model the block did not read with `model()`, unless its type is listed in `unguardedWrites`, which cannot list a guarded type. `add(entity)` adds a new entity with no proof; a child updates or deletes entities. A child run with `execute` may not register a guarded model, and a guarded unit of work never runs as a child.

One proof runs one unit of work: the params of one attempt wrap it once, and only a later attempt of the same run may wrap it again. A proof wrapped twice in one attempt, or wrapped by another run, is refused when the params wrap it. A retry accepts a proof no earlier attempt of its run wrapped, and reloads it.

```kotlin
object Move : Action { override val name = "employee.move" }

class MoveProof(override val principal: Manager, override val target: Employee) : Proof<Employee, Employee>() {
    override val action = Move
    override suspend fun checkAgain(reloaded: Employee): Employee {
        check(principal.manages(reloaded)) { "not managed" }
        return reloaded
    }
}

val guarding = Guarding(Employee::class)

class MoveEmployeeUow(
    executionContext: ExecutionContext,
    private val department: Department,
) : GuardedUnitOfWork<Manager, MoveProof, MoveEmployeeUow.Params, Employee>(
    executionContext, Configuration.default(), guarding, unguardedWrites = setOf(),
) {
    @Serializable
    data class Params(val employee: Proven<MoveProof, Employee>) : UowParams<Params>

    override suspend fun tryPerform(principal: Manager, params: Params) = changes {
        update(params.employee.model()) { changeDepartment(department) }
    }
}

// where the permission check issued the proof
uowx.execute(MoveEmployeeUow::class, manager) {
    MoveEmployeeUow.Params(proven(proof) { employeeQueries.get(proof.target.id()) })
}
```

A proof whose check admits only some states of a sealed model declares the type of those states as `M`. Its `target` is of that type when the application issues it, `checkAgain` narrows the reload, and the block reads an `M` with no cast:

```kotlin
object Rename : Action { override val name = "department.rename" }

class RenameProof(override val principal: Manager, override val target: OrphanedDepartment) :
    Proof<Department<*>, OrphanedDepartment>() {
    override val action = Rename
    override suspend fun checkAgain(reloaded: Department<*>): OrphanedDepartment {
        check(principal.manages(reloaded)) { "not managed" }
        return when (reloaded) {
            is OrphanedDepartment -> reloaded
            is OwnedDepartment -> error("the department has a boss now")
        }
    }
}

@Serializable
data class Params(val department: Proven<RenameProof, OrphanedDepartment>) : UowParams<Params>

// in the block: val department: OrphanedDepartment = params.department.model()
```

The audit row holds a `Proven` field as `{"action": ..., "target": ...}`, where `target` is the model id.

A spec runs an attempt as the executor does, without the write, from the factory and the params lambda an `execute` call takes. `firstAttempt` and `retry` of the eva-test spec bases build the attempt's context, the unit of work with it and the params, run `tryPerform`, apply the executor's checks and return the changes. A retry first runs the first attempt as `firstAttempt` does and discards its changes, as the executor does when that attempt's write fails; then it runs the second attempt, where a guarded block reloads each proven model and a `ModelParam` loads its model again. Both work for every base. The runner runs the unit of work as the top unit of a run. A unit that runs only as a child and hands a model back for its parent to register fails the executor's result check there; run it through its parent, or call `tryPerform` directly.

```kotlin
class MoveEmployeeUowSpec : UowShouldSpec({
    val move = { ctx: ExecutionContext -> MoveEmployeeUow(ctx, sales) }

    should("move the employee the proof is for") {
        val changes = move.firstAttempt(manager) { Params(proven(proof) { error("the first attempt does not reload") }) }
        changes verifyInOrder {
            updates<Employee> { departmentId shouldBe sales.id() }
            emits<DepartmentChanged> { newDepartmentId shouldBe sales.id() }
            returns { departmentId shouldBe sales.id() }
        }
    }

    should("refuse a retry when the employee moved out of the manager's reach") {
        shouldThrow<IllegalStateException> { move.retry(manager) { Params(proven(proof) { movedAway }) } }
    }
})
```

#### Touch: a model the decision depends on

`touch(model)` in a guarded block registers a model the block read and did not change, and makes the write run `UPDATE ... SET version = version + 1 WHERE id = ? AND version = ?`. The write fails stale if another write changed the model after it was read, so a decision that depends on the model is not written over a state it did not see. It writes no event and no other column, `record_updated_at` included. `update` must accept the model, as for any write: read it with `model()`, or list its type in `unguardedWrites`. A model with unsaved changes is refused, because the touch would drop its write. A spec verifies it with `touches<M> { }`.

```kotlin
override suspend fun tryPerform(principal: Manager, params: Params) = changes {
    val department = touch(params.department.model())
    add { Employee.hire(params.name, department) }
}
```

Touch a model only where a concurrent write to it must fail the decision: every unit that touches one row conflicts with every other write of that row.

#### A chain of guarded units of work

`uowx.compose(principal, retry)` runs guarded units of work one after the other and writes them in one transaction. Each unit writes the `uow_events` row a standalone `execute` would write for it. `then(factory) { params }` adds one unit, `thenEach({ items }, factory) { item -> params }` adds one unit per item, and `execute()` returns the steps' results, nested left to right in pairs. The chain behaves like running its units one `execute` after the other wherever one transaction allows; the last item below lists where it does not.

```kotlin
val (department, moved) = uowx.compose(manager, StaleRecordFixedRetry.DEFAULT)
    .then(renameDepartment) { RenameDepartmentUow.Params(proven(departmentProof) { reloadDepartment() }, "Platform") }
    .thenEach({ employees.ofDepartment(departmentId) }, moveEmployee) { employee ->
        MoveEmployeeUow.Params(proven(proofFor(employee)) { reloadEmployee(employee) }, "moved with the department")
    }
    .execute()
```

- **Steps.** Every step is a guarded unit of work for the chain's principal type, and the chain starts with `then`; anything else does not compile. Each unit's block starts from the changes of the units before it. Its own `finish` judges it.
- **Each attempt decides again.** Every lambda runs in each attempt, under the primary connection flag: a retry lists the items again from the primary, builds every params again and wraps every proof again. A proof can be issued inside a params lambda: only that unit reads it, in that attempt.
- **One clock per attempt.** Every unit's block in one attempt reads the same instant from its `clock`, so the units decide on one `now`; a retry, or the attempt that runs again without a dropped unit, reads a new one. The params and items lambdas get no clock.
- **Earlier results.** A later `then`'s params lambda and a `thenEach`'s items lambda get the results of the steps before, nested as the chain's result is: `.then(next) { (department, moved) -> ... }`. They are what the blocks of that attempt returned, before the write, so use them for values such as ids. A model in them that has unsaved changes cannot be wrapped with `proven(...)`. A lambda that does not name the parameter ignores it.
- **Item order.** List the items in a stable order, for example sorted by id. The rows of keyed units take the unique index's locks in that order, and two chains that take them in different orders can deadlock.
- **One unit writes each guarded model.** When a later unit starts, the guarded models an earlier unit added or updated are locked. The later unit, and every child it composes, may not read one with `model()`, register it, or own another instance of it in an aggregate: that throws `ChainOverlapException` before anything is written. A guarded model an earlier unit only kept or touched stays shareable, and an unguarded model merges as composition merges it.
- **One version per model.** Each unit decides on the stored state it read. A later unit that registers, keeps, touches or reads with `model()` a model at another version than an earlier unit decided it on decided on another stored state: the chain throws `StaleRecordException` before the write, and retries. A unit's own registrations and those of its composed children are compared with no other, as under `execute`.
- **Results.** Each step's result is built over the chain's changes, so a model one unit kept and a later unit changed comes back as written. A bare model and a collection of models are roundtripped; any other container of models needs `roundtrip { }`. A result whose model a later unit moved to another state class is refused before the write, after the version check, so a conflict retries first.
- **Configuration.** The chain retries as a whole, with the `retry` given to `compose`. It writes in `WriteTxScope.FLUSH`, in one order: one `PersistOrder.Custom` if any unit has one, `Unspecified` if every unit says so, and registration order otherwise. A unit configured with `FULL_UOW` or `returnRoundtrippedModels = false`, and units that hold different `Guarding` instances, are refused.
- **The rows.** Each unit's row carries its own name, params and idempotency key, the chain's principal, and the events its block raised: an event goes to the row of the first unit whose changes hold it, which is the unit that raised it. The rows are inserted after the models, in run order, and published in that order after the commit; if a publish throws, the later rows are not published and the commit stands. Each unit's span carries its row's id; a chain of one `then` carries it on the chain's span instead, as `execute` does. `compose(principal, retry, name)` names the chain's span, its timers and its retry log; by default they take the first unit's name. `model.event` counts each unit's events under its own name.
- **Idempotency keys.** A unit's key dedupes its row on name and key, as under `execute`, so a chained unit and the same unit run standalone dedupe against each other. Two units of one attempt with one name and key are refused before the second one's block.
- **Failures.** When the retry grants no more attempts, a failure that one unit owns goes to that unit's `onFailure`, under the primary connection flag: a unique violation of its row, or of a model only its row holds events for, and any failure of a chain of one `then`. Under `PersistOrder.Unspecified` the repositories write one batch per exact class and kind of change and name the batch's first model, so a model's violation is owned only by the one unit that writes into that batch. Under `Unspecified`, a violation among models of one class that several units add has no owner and is rethrown, so a chain whose units should answer such a violation uses registration order or a custom one. The owner's answer becomes its result, and the chain runs again without it, in an attempt that takes no retry and no delay; later lambdas get that answer among the earlier results. A keyed unit is found again by its name and key, and an unkeyed `then` step by its place, both before its block runs. An unkeyed `thenEach` item has no such identity, so a failure it owns is rethrown. Each unit is dropped once, and a run drops no more units than the failed attempt listed. A failure no unit owns is rethrown, and no `onFailure` runs.
- **All or nothing.** `uowx.compose(principal, retry).allOrNothing()` starts a chain that never answers a failure from a unit's `onFailure`: every failure the retry does not take is rethrown, a one-unit chain's included, and a failed write leaves nothing written. By default a unit that owns the failure answers and is dropped, so a chain fails as its units would one `execute` after another.
- **Told on failure.** `execute { units, ex -> ... }` takes a `ChainFailed`, told once before the chain rethrows: the units whose block started in the failing attempt, in order, each with its name and the params it ran with. A unit an earlier attempt dropped, a unit whose params lambda threw, and the units of earlier attempts are not listed. It runs after the transaction ended, outside the primary connection flag, and is never told when the chain returns. The exception thrown is the one `execute()` throws; a listener that throws adds its exception to it as suppressed.
- **Cost.** A chain whose N keyed units are all stored already costs N rollbacks and about N²/2 blocks, since each attempt finds one of them. A keyed `thenEach` over many items is a poor fit: run each item with `execute`, or have the unit look its key up first.
- **What still differs from one `execute` after another.** A later unit does not see an earlier unit's writes in the database: its reads run before the write, and it sees the earlier units only through its block's starting changes and through their results. A failure rolls every unit back, and a failure no unit owns is rethrown where a standalone run of the failing unit would answer from its `onFailure`. One retry covers the chain, and the units' own retries are ignored. Guarded models are locked and versions checked across units, as above. A dropped unit's `onFailure` runs before the other units' writes are stored, the chain's lambdas and blocks can run more than once even with no retry, and in a chain `onFailure` runs under the primary connection flag, which `execute` does not do. Earlier results are passed as the blocks returned them, not as written. The rows share `occurred_at`, and the chain's timers time the whole chain.

### Sagas

A saga is a state machine that moves through a fixed set of steps until it reaches an outcome. It drives a business process that spans several units of work, often with calls to external services in between. Each unit of work commits on its own, so a saga as a whole is not a transaction.

```kotlin
dependencies {
    implementation("team.razz.eva:eva-saga:$eva_version")
}
```

#### Writing a saga

A saga declares its intermediary steps (states it passes through) and terminal steps (outcomes it ends in) as two sealed hierarchies, then implements two functions:
- `init` returns the first step from the principal and params.
- `next` returns the step that follows an intermediary step.

```kotlin
class PayOutSaga(
    private val payOutQueries: PayOutQueries,
    private val uowx: UnitOfWorkExecutor,
    private val bank: BankClient,
    sagaExecutionContext: SagaExecutionContext,
    observers: List<SagaObserver<ServicePrincipal, Params>>,
) : Saga<ServicePrincipal, PayOutSaga.Params, PayOutSaga.Intermediary, PayOutSaga.Terminal, PayOutSaga>(
    sagaExecutionContext,
    observers,
) {

    data class Params(val payOutId: PayOut.Id)

    sealed interface Intermediary : Saga.Intermediary<PayOutSaga> {
        data class Requested(val payOut: PayOut) : Intermediary
        data class Approved(val payOut: PayOut) : Intermediary
    }

    sealed interface Terminal : Saga.Terminal<PayOutSaga> {
        data class Sent(val payOut: PayOut) : Terminal
        data class Rejected(val payOutId: PayOut.Id) : Terminal
    }

    override suspend fun init(principal: ServicePrincipal, params: Params): Step<PayOutSaga> =
        when (val payOut = payOutQueries.get(params.payOutId)) {
            is RequestedPayOut -> Intermediary.Requested(payOut)
            is ApprovedPayOut -> Intermediary.Approved(payOut)
            is SentPayOut -> Terminal.Sent(payOut)
            is RejectedPayOut -> Terminal.Rejected(payOut.id())
        }

    override suspend fun next(principal: ServicePrincipal, currentStep: Intermediary): Step<PayOutSaga> =
        when (currentStep) {
            is Intermediary.Requested -> Intermediary.Approved(
                uowx.execute(ApprovePayOutUow::class, principal) {
                    ApprovePayOutUow.Params(currentStep.payOut.id())
                },
            )
            is Intermediary.Approved -> {
                val reference = bank.send(currentStep.payOut)
                Terminal.Sent(
                    uowx.execute(MarkPayOutSentUow::class, principal) {
                        MarkPayOutSentUow.Params(currentStep.payOut.id(), reference)
                    },
                )
            }
        }
}
```

Run it with `resume`, which returns the terminal step the saga ended in:
```kotlin
val outcome: PayOutSaga.Terminal = payOutSaga.resume(principal, PayOutSaga.Params(payOutId))
```

#### How a run proceeds

A run is one `resume` call. Usually it has a single attempt, but a failure can [restart](#restarts) the saga, and each restart is a new attempt within the same run.

Each attempt starts with `init`. A terminal step ends the run. An intermediary step is passed to `next`, and its result is handled the same way until a terminal step is reached.

Eva persists nothing about a run, so where a `resume` picks up is decided entirely by `init`. A later `resume` with the same params (after a crash, from a retry or from a scheduled job) skips work that already committed only if `init` reads persisted state and returns the step that follows the last committed work, as `PayOutSaga` does above. An `init` that always returns the same step repeats every step on each `resume`. Even with such an `init`, a run can die between a step's external call and the unit of work that records it, so make that work idempotent, e.g. with an [idempotency key](#idempotency).

To guard against loops, each step class can be reached only once within an attempt, so a faulty `next` cannot cycle through steps forever. If `next` returns a step whose class the attempt already passed through, the saga throws `SagaHaltException`, which is handled like any other failure. Steps are compared by class, not by value, so within an attempt a saga cannot return to a step it already passed, even with different data. To repeat work, throw and let `onException` and `restartAfter` [restart the saga](#restarts), or end in a terminal step and `resume` it again later.

Keep per-run data in steps, never in saga fields: a saga instance is usually shared, and concurrent `resume` calls would overwrite each other's fields. `next` receives only the principal and the current step, so a step must carry whatever the steps after it need from params. The engine itself keeps no per-run state on the instance.

#### Failures

An `Exception` thrown by `init` or `next` is passed to `onException`. The default `onException` rethrows `ex`. Overriding `onException` is optional. If `next` threw, `currentStep` is the step it was handling. If `init` threw, `currentStep` is `null`. What `onException` does decides how the run ends:

| `onException` | `resume` |
|---|---|
| returns a terminal step | returns that terminal |
| returns `null` | restarts the saga if `restartAfter` allows it, otherwise throws the original exception |
| throws (the default rethrows `ex`) | throws what `onException` threw |

```kotlin
override suspend fun onException(
    ex: Exception,
    principal: ServicePrincipal,
    params: Params,
    currentStep: Intermediary?,
): Terminal? = when (ex) {
    is BankRejectedException -> Terminal.Rejected(params.payOutId)
    is BankUnavailableException -> null
    else -> throw ex
}
```

#### Restarts

A restart begins a new attempt within the same run (same `runId`, new `attemptId`, see [Run identity](#run-identity)): `init` is called again with the same principal and params. Like a later `resume`, it skips the failed attempt's committed work only if `init` returns the step that follows the last committed work. Override `restartAfter` to decide whether to restart and how long to wait first:
```kotlin
override suspend fun restartAfter(attempt: Int, ex: Exception): Duration? =
    Duration.ofSeconds(1).takeIf { attempt < 4 }
```
`attempt` is the zero-based index of the attempt that just failed. Return the delay before the next attempt, or `null` to stop and throw `ex`. The default waits 100 ms and restarts at most twice, so a run makes at most three attempts. `Duration.ZERO` restarts immediately. A negative duration throws `IllegalArgumentException` (with `ex` as its cause) without notifying [observers](#observers) or recording an outcome. A policy that never returns `null` keeps restarting for as long as attempts fail and `onException` returns `null`.

#### Cancellation and errors

- When the coroutine calling `resume` is cancelled, the `CancellationException` propagates straight out. `onException` is not called, nothing restarts, [observers](#observers) get no `Failed` notification and no outcome is recorded.
- A `TimeoutCancellationException` from a `withTimeout` inside a step, while the caller is still active, is an ordinary step failure and goes through `onException`.
- A `Throwable` that is not an `Exception` (an `Error`) propagates immediately without reaching `onException`.

#### Run identity

Every attempt is described by a `SagaRun`, which [observers](#observers) receive with each notification:

| Field | Meaning |
|---|---|
| `runId` | One per `resume` call, shared by all of its attempts |
| `attemptId` | New for every attempt |
| `parentAttemptId` | The attempt this one restarted from, `null` for the first |
| `attempt` | Zero-based attempt index |
| `sagaName` | The saga's name |
| `principal`, `params` | What `resume` was called with |

`sagaName` defaults to the saga class's simple name and names the saga's [spans and metrics](#telemetry). Override it to keep a stable name, e.g. so that dashboards and alerts survive a class rename:
```kotlin
override val sagaName = "CustomPayOutSaga"
```

#### Observers

Pass a list of observers to the saga's constructor to react to its progress: logging, persisting an audit trail, alerting. An observer implements `SagaObserver`, whose only function, `onNotification`, the saga calls with a `SagaNotification` each time an attempt starts, moves to another step, ends or fails.
```kotlin
class LoggingSagaObserver<PRINCIPAL : Principal<*>, PARAMS> : SagaObserver<PRINCIPAL, PARAMS> {

    override suspend fun onNotification(notification: SagaNotification<PRINCIPAL, PARAMS>) {
        when (notification) {
            is Resumed -> logger.info { "${notification.run} started at ${notification.first}" }
            is Transitioned -> logger.info { "${notification.run} ${notification.from} -> ${notification.to}" }
            is Terminated -> logger.info { "${notification.run} ended at ${notification.terminal}" }
            is Failed -> logger.warn(notification.ex) { "${notification.run} failed, restarting: ${notification.willRestart}" }
        }
    }

    private companion object {
        private val logger = KotlinLogging.logger {}
    }
}
```

| Notification | Sent when | Fields besides `run` |
|---|---|---|
| `Resumed` | `init` returned the first step of an attempt | `first`, `stepElapsed` |
| `Transitioned` | `next` returned a step, terminal steps included | `from`, `to`, `stepElapsed` |
| `Terminated` | the attempt reached a terminal step returned by `init` or `next` | `terminal`, `attemptElapsed`, `runElapsed` |
| `Failed` | an attempt failed, once per failed attempt | `step` (`null` when `init` threw), `ex`, `mappedTo`, `willRestart`, `attemptElapsed`, `runElapsed` |

A run that succeeds sends `Resumed`, one `Transitioned` for each `next` call, and `Terminated`. An attempt that fails ends with `Failed` instead of `Terminated`, including when `onException` maps the failure to a terminal: `mappedTo` then holds that terminal. A failed attempt that will be restarted has `willRestart = true`. The `*Elapsed` fields are `Duration`s: `stepElapsed` is how long the `init` or `next` call that produced the step took, `attemptElapsed` is the time spent in the current attempt so far, and `runElapsed` is the time since `resume` was called, restarts and their delays included.

Observers are called one at a time in list order, and the saga waits for each before moving on, so a slow observer slows the saga. Every call is bounded by the observer timeout, 500 ms by default and configurable through the [execution context](#execution-context). An observer that throws an `Exception` or runs out of time is logged at `WARN` and counted in the `saga.observer.failure` [metric](#telemetry). The saga carries on and the remaining observers still run, but nothing the observer did before failing is undone. The timeout is a `withTimeout`, so it only interrupts an observer at a suspension point. Unlike an `Exception`, an `Error` thrown by an observer is not swallowed: it aborts the saga, just like an `Error` thrown by `init` or `next`.

#### Execution context

Pass a `SagaExecutionContext` to the saga's constructor to configure telemetry and the observer timeout:
```kotlin
val context = sagaExecutionContext(
    otel = GlobalOpenTelemetry.get(),
    observerTimeout = Duration.ofSeconds(1),
)
```
`otel` defaults to `OpenTelemetry.noop()`, which emits nothing. `observerTimeout` must be at least one millisecond.

#### Telemetry

Sagas emit spans and metrics through OpenTelemetry, using the tracer and meter named `eva`.

| Span | Covers | Details |
|---|---|---|
| `<sagaName>` | the whole `resume` call, all attempts included | `saga.run_id`; `saga.attempt_count`, the number of attempts so far; `saga.terminal` when the run ended in a terminal step, mapped ones included. An `exception` event for every failure that was mapped or restarted, and a `saga.restart` event per restart carrying the new attempt's `saga.attempt_id`, `saga.parent_attempt_id` and `saga.attempt`. `ERROR` status when `resume` throws. |
| `<sagaName>-init` | every `init` call | `ERROR` status when `init` throws |
| `<StepName>-intermediate` | every `next` call, named after the step passed to it | `ERROR` status when `next` throws |
| `<sagaName>-onResumed`, `-onTransition`, `-onTerminated`, `-onFailed` | every observer dispatch, only when the saga has observers | `ERROR` status when an observer throws an `Error` |

| Metric | Counts | Attributes |
|---|---|---|
| `saga.outcome` | `resume` calls, by how they ended. Runs that were cancelled, hit an `Error` or returned a negative restart backoff are not counted. | `saga.name`; `saga.outcome`: `terminal` (reached a terminal step), `mapped` (`onException` returned a terminal), `rethrew` (`onException` threw) or `gave_up` (`restartAfter` returned `null`); `saga.terminal`: the terminal's class name or `none` |
| `saga.restart` | restarts | `saga.name`; `saga.attempt`, the index of the attempt being started; `saga.exception`, the failure's class name |
| `saga.observer.failure` | observer calls that threw or timed out | `saga.name`; `saga.observer.outcome`: `threw` or `timed_out` |

A `PayOutSaga` run without observers, whose bank call fails once and is restarted, produces this trace (arrows show the step each call returned):
```text
PayOutSaga                        saga.attempt_count=2, saga.terminal=Sent
├── PayOutSaga-init               → Requested
├── Requested-intermediate        → Approved
│   └── ApprovePayOutUow
│       ├── ApprovePayOutUow-perform
│       └── ApprovePayOutUow-persist
├── Approved-intermediate         ERROR: BankUnavailableException
├── PayOutSaga-init               → Approved (the approval already committed)
└── Approved-intermediate         → Sent
    └── MarkPayOutSentUow
        ├── MarkPayOutSentUow-perform
        └── MarkPayOutSentUow-persist
```
The root span also carries an `exception` event for the `BankUnavailableException` and a `saga.restart` event for the second attempt. With observers, an `-onResumed`, `-onTransition`, `-onTerminated` or `-onFailed` span appears next to each step span, as a sibling under the root.

#### Testing sagas

`eva-test` provides `SagaShouldSpec` and `SagaBehaviorSpec`, which call a saga's protected functions directly so each step can be tested on its own: `afterParams` calls `init`, `afterNext` calls `next`, and `afterOnException` (in `SagaShouldSpec` only) calls `onException`.
```kotlin
dependencies {
    testImplementation("team.razz.eva:eva-test:$eva_version")
}
```
```kotlin
class PayOutSagaSpec : SagaShouldSpec<ServicePrincipal, Params, Intermediary, Terminal, PayOutSaga>({
    val principal = ServicePrincipal(Principal.Id("eva-id"), Principal.Name("eva"))
    val payOutQueries = mockk<PayOutQueries>()
    setSaga(PayOutSaga(payOutQueries, mockk(), mockk(), sagaExecutionContext(), listOf()))

    should("resume an approved pay-out from Approved") {
        val payOut = approvedPayOut()
        coEvery { payOutQueries.get(payOut.id()) } returns payOut

        afterParams(principal, Params(payOut.id())) shouldBe Intermediary.Approved(payOut)
    }

    should("end a pay-out the bank rejected as Rejected") {
        val payOutId = PayOut.Id(UUID.randomUUID())

        afterOnException(BankRejectedException(), principal, Params(payOutId), null) shouldBe Terminal.Rejected(payOutId)
    }
})
```
To test an observer, build notifications yourself. `SagaRun.first` creates a run, and `restarted()` creates the attempt that follows it:
```kotlin
val run = SagaRun.first("PayOutSaga", principal, params)
observer.onNotification(Resumed(run, Intermediary.Requested(payOut), Duration.ofMillis(5)))
observer.onNotification(Resumed(run.restarted(), Intermediary.Requested(payOut), Duration.ofMillis(5)))
```

### Event sourcing

#### Transactional outbox 
Eva employs the [outbox pattern](https://microservices.io/patterns/data/transactional-outbox.html) for event distribution. In short: events are written to the same database and in the same transaction as models. The same transactional guarantees apply to both models and events. The events schema and migrations are provided by Eva - you can find SQL sources [here](/eva-events-db-schema/src/main/resources/com/razz/eva/events/db/V001__create_events.sql) and persistence logic [here](eva-repository/src/main/kotlin/com/razz/eva/repository/JooqEventRepository.kt). Eva is not in charge of further distribution of such events; however, there are several open-source frameworks available, for instance [Kafka Connect](https://docs.confluent.io/platform/current/connect/index.html) and [Debezium](https://debezium.io/documentation/reference/2.0/tutorial.html).

#### Custom event publisher
When desired, events can be published through a custom implementation of [EventPublisher](eva-events/src/main/kotlin/com/razz/eva/events/EventPublisher.kt). This publisher has to be passed to `Persisting` as an optional parameter as demonstrated below:
```kotlin
val persisting: Persisting = Persisting(
    transactionManager = persistenceModule.transactionManager,
    modelRepos = repositoryModule.modelRepos,
    eventRepository = eventRepository,
    eventPublisher = eventPublisher,
    paramsSerializer = KotlinxParamsSerializer(),
)
```
Events are passed to the publisher outside the scope of the transaction once models are persisted. If persisting of models fails, no events are passed to the publisher. Publisher failure does not affect model persisting. Eva provides a simple in-memory [eventbus](eva-eventbus/src/main/kotlin/com/razz/eva/eventbus/InMemoryEventBus.kt) implementation for your convenience. This eventbus implements the `Publisher` interface and accepts multiple `EventConsumer`s to which it distributes published events. This implementation provides FIFO guarantees for published events and does not provide any guarantees regarding distribution resilience. We strongly suggest following the `transactional outbox` approach if at-least-once event delivery is a requirement.

### Unit of work validation
After writing your first unit of work, you probably want to know - how do I test it?

We provide a verification DSL, so you can write unit tests and verify results of your unit of work.
Use the `verifyInOrder` function to start the verification process.
```kotlin
    CreateWalletUow(queries, clock).tryPerform(principal, params) verifyInOrder {
        // Model verification
        adds<Wallet> { model -> ... }
        addsEq(expectedModel)
        
        updates<Wallet> { model -> ... }
        updatesEq(expectedModel)

        // Entity verification (same methods, distinguished by type parameter)
        adds<Tag> { entity -> ... }
        addsEq(expectedTag)

        updates<Tag> { entity -> ... }
        
        deletes<Tag> { entity -> ... }
        deletesEq(expectedTag)

        // Event verification
        emits<WalletEvent> { event -> ... }
        emitsEq(expectedEvent)
    
        returns { result -> ... }
    }
```
The `adds`, `updates` and `addsEq` methods work for both Models and Entities -- the correct verification is chosen based on the type parameter. Entity-specific methods `deletes` and `deletesEq` are available for `DeletableEntity` types.

You can check some examples [here](eva-uow/src/test/kotlin/com/razz/eva/uow/UnitOfWorkDemoSpec.kt)

### Idempotency
Sometimes something goes wrong and your service doesn't respond within the deadline. You want to retry, but you are afraid of creating duplicates or unnecessary models, so your DB becomes inconsistent.

To prevent this, people use the [idempotency key](https://stripe.com/docs/api/idempotent_requests) pattern.
A unit of work allows you to define an idempotency key in params, so you can safely retry.
```kotlin
    @Serializable
    data class Params(
        val id: String,
        val currency: String,
        override val idempotencyKey: IdempotencyKey,
    ) : UowParams<Params>
```
The idempotency key can be shipped as a standalone artifact outside your service, e.g. if you want to pass it via an HTTP request.
```kotlin
    implementation("team.razz.eva:eva-idempotency-key:$eva_version")
```

### Paging
Out of the box Eva supports paging for your data when it is not possible to return all results in one request.
First, you need to add the paging module to your dependencies:
```kotlin
    implementation("team.razz.eva:eva-paging:$eva_version")
```
Second, you need to define your [PagingStrategy](eva-repository/src/main/kotlin/com/razz/eva/repository/PagingStrategy.kt). For now, we support paging by timestamp only.
```kotlin
    object WalletPaging : PagingStrategy<UUID, Wallet.Id, Wallet, Wallet, WalletRecord>(Wallet::class) {

        override fun tableTimestamp() = WALLET.EXPIRE_AT
    
        override fun tableId() = WALLET.ID
    
        override fun tableOffset(modelOffset: ModelOffset) = UUID.fromString(modelOffset)
    
        override fun modelTimestamp(model: Wallet) = model.expireAt
    
        override fun modelOffset(model: Wallet) = model.id().stringValue()
    }
```
Now we can implement a method in our repository to get pages.
```kotlin
    suspend fun wallets(currency: Currency, page: TimestampPage) = findPage(
        condition = WALLET.CURRENCY.eq(currency.currencyCode),
        page = page,
        pagingStrategy = WalletPaging,
    )
```
That's all! This method returns an object of [PagedList](eva-paging/src/main/kotlin/com/razz/eva/paging/PagedList.kt). It provides a part of your requested results and the next page to query the next part.

### Error handling
One day you are going to face a lot of concurrent units of work.
This leads to concurrent modification of the same models. But our units of work are transactional, so we guarantee consistency of your models.
In case of concurrent modification, the unit of work throws [StaleRecordException](eva-persistence/src/main/kotlin/com/razz/eva/persistence/PersistenceException.kt).
By default, we do one retry for this kind of exception, but you can change this strategy
```kotlin
val configuration = UnitOfWork.Configuration(
    retry = StaleRecordFixedRetry(attempts = 3, staleRecordDelay = Duration.ofMillis(100)),
)

class CreateWalletUow(
    private val queries: WalletQueries,
    clock: Clock
) : UnitOfWork<ServicePrincipal, Params, Wallet>(clock, configuration = configuration) {
```

Your database schema can also have some constraints, e.g. a unique index. We don't want you to deal with this kind of exception outside of your unit of work.
You can intercept these exceptions and throw your business exception or return some fallback result.

In our `CreateWalletUow` we check if a wallet with the same id already exists.
But we can face a situation where a wallet with the same id was created during unit of work execution.
Let's intercept this error and return the already created wallet. We can also handle a DB constraint and throw a more meaningful exception.

```kotlin
override suspend fun onFailure(params: Params, ex: PersistenceException): Wallet = when(ex) {
    is UniqueModelRecordViolationException -> checkNotNull(queries.find(Wallet.Id(UUID.fromString(params.id))))
    is ModelRecordConstraintViolationException -> throw IllegalArgumentException("${params.currency} is invalid")
    else -> throw ex
}
```

### Write transaction scope
By default a unit of work runs `tryPerform` reads on the primary outside of a transaction, each on its own pooled connection,
and opens the write transaction only for the flush (`WriteTxScope.FLUSH`).
A fast, database-bound unit of work can opt into `WriteTxScope.FULL_UOW`: one transaction on a single pooled connection
spans `tryPerform` and the flush, and reads join it through the connection in the coroutine context,
cutting pool acquisitions from one per read plus one for the flush down to one per attempt.
```kotlin
val configuration = UnitOfWork.Configuration(
    writeTxScope = WriteTxScope.FULL_UOW,
)
```
The connection and the open transaction are held for the whole attempt, so do not use `FULL_UOW` for units of work
that call external services, do heavy CPU work or run parallel reads inside `tryPerform`.

### Write order
A unit of work writes its model changes in one transaction, one after the other in the order they were registered:
`PersistOrder.Registration`, the default. An `update` locks its row until the transaction ends, so the write order is
the order the rows are locked in, and two units of work that update the same rows in opposite orders can deadlock.
Give them one order with `persistOrder`:
```kotlin
// Departments first, by id; every other model keeps its registration order after them.
object DepartmentsFirst : PersistOrder.Custom {
    override fun compare(a: Model<*, *>, b: Model<*, *>): Int = when {
        a is Department<*> && b is Department<*> -> a.id().stringValue().compareTo(b.id().stringValue())
        a is Department<*> -> -1
        b is Department<*> -> 1
        else -> 0
    }
}

val configuration = UnitOfWork.Configuration(
    persistOrder = DepartmentsFirst,
)
```
- `PersistOrder.Registration` writes the models as registered.
- `PersistOrder.Custom` is a `Comparator` of models: eva sorts them with it, stably, and writes them one after the
  other. Models it ranks equal keep their registration order. It sorts the flattened changes, each aggregate root
  followed by its owned models, and under composition the rows of the parent and of every child. Rank the models the
  order is about, put every other model in one rank of its own, and return 0 between two models of that rank. `compare`
  must be a total order: an inconsistent one can fail the write before it starts. An order that ranks a new owned model
  before its new root breaks a foreign key that registration order kept. Implement it as a named object (one instance)
  or a data class, because composition compares orders with `==`. An order built for each unit of work, such as an
  anonymous object or a capturing lambda, equals only itself.
- `PersistOrder.Unspecified` promises no order: models are written in batches per model class, updates before
  inserts, entities in batches per class and kind, and the batches run in parallel where the transaction manager
  pipelines. A unit of work that adds or updates an aggregate that owns entities is refused in this order.

In every order the model events are stored and published in registration order. In `Registration` and `Custom`
order the entity changes are written after the model changes: first the owned entities of the aggregates the unit
adds or updates, every delete, then every update, then every insert, and then the entity changes the unit registered,
as registered. A unit that adds or updates an aggregate that owns entities needs `PersistOrder.Registration` or a
`PersistOrder.Custom`. `verifyInOrder` checks the model
changes in the order they are written (as registered for `Unspecified`). The order is the one the changes carry:
that of the unit of work whose `changes { }` built them, so a unit that returns changes another unit built writes
in that unit's order. A composed child's custom order carries up to its parent (see
[Which unit of work base](#which-unit-of-work-base)).

### Tracing and Monitoring
If you care about your system's performance, you want to collect metrics so you can create alerts and investigate issues.
We allow you to collect some metrics via [Micrometer framework](https://micrometer.io/) and do instrumentation with [Opentracing](https://opentracing.io/).
Both frameworks provide interfaces, and you can choose your own implementation for how you want to collect metrics.
In this example we use [Prometheus](https://prometheus.io/) and [Jaeger](https://www.jaegertracing.io/) implementations.
> Don't forget to add Jaeger and Prometheus dependencies to your project
```kotlin
    val meterRegistry = PrometheusMeterRegistry(DEFAULT)

    val uowx: UnitOfWorkExecutor = UnitOfWorkExecutor(
        persisting = persisting,
        tracer = tracer("wallet-service"),
        meterRegistry = meterRegistry,
        factories = listOf(
            CreateWalletUow::class withFactory { CreateWalletUow(walletRepo, clock) },
        ),
    )
```

### Non-blocking persistence
In the beginning we suggested you add *eva-persistence-jdbc* to your dependencies and explained how to configure **JdbcTransactionManager**.
Under the hood it uses classic _blocking_ [Java JDBC driver](https://docs.oracle.com/javase/tutorial/jdbc/basics/processingsqlstatements.html).


But we also ship a non-blocking version of *TransactionManager* - **VertxTransactionManager**, based on [Vert.x](https://vertx.io/docs/vertx-pg-client/java/).
Add this implementation to your dependencies
```kotlin
    implementation("team.razz.eva:eva-persistence-vertx:$eva_version")
```

Configuration:
```kotlin
val transactionManager = VertxTransactionManager(
    primaryProvider = PgPoolConnectionProvider(
        poolProvider(primaryConfig, true, meterRegistry)
    ),
    replicaProvider = PgPoolConnectionProvider(
        poolProvider(replicaConfig, false, meterRegistry)
    )
)
val queryExecutor = VertxQueryExecutor(transactionManager)

private fun poolProvider(config: DatabaseConfig, isPrimary: Boolean, meterRegistry: MeterRegistry): PgPool {
    val vertx = vertx(
        VertxOptions()
            .setMetricsOptions(
                MicrometerMetricsOptions()
                    .setMicrometerRegistry(meterRegistry)
                    .setLabels(setOf(POOL_NAME, POOL_TYPE, REMOTE, NAMESPACE))
                    .setEnabled(true)
            )
    )
    check(config.nodes.size == 1 || !isPrimary) {
        "Primary pool must be configured with single db node"
    }
    val options = config.nodes.map { node ->
        PgConnectOptions().apply {
            cachePreparedStatements = true
            preparedStatementCacheMaxSize = 2048
            preparedStatementCacheSqlFilter = Predicate { sql -> sql.length < 10_000 }
            pipeliningLimit = 256
            user = config.user.toString()
            password = config.password.showPassword()
            host = node.host()
            database = config.name.toString()
            port = node.port()
        }
    }
    return PgPool.pool(vertx, options, PoolOptions().apply { maxSize = config.maxPoolSize.value() })
}
```

# License
Eva is distributed under the terms of the Apache License (Version 2.0). See [license file](LICENSE) for details.
