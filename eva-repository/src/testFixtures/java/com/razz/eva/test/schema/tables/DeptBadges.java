package com.razz.eva.test.schema.tables;

import java.util.Collection;
import java.util.UUID;

import com.razz.eva.test.schema.DefaultSchema;
import com.razz.eva.test.schema.Keys;
import com.razz.eva.test.schema.tables.records.DeptBadgesRecord;
import org.jooq.Condition;
import org.jooq.Field;
import org.jooq.Name;
import org.jooq.PlainSQL;
import org.jooq.QueryPart;
import org.jooq.SQL;
import org.jooq.Schema;
import org.jooq.Select;
import org.jooq.Stringly;
import org.jooq.Table;
import org.jooq.TableField;
import org.jooq.TableOptions;
import org.jooq.UniqueKey;
import org.jooq.impl.DSL;
import org.jooq.impl.SQLDataType;
import org.jooq.impl.TableImpl;


/**
 * Written by hand in the shape jOOQ generates, for the <code>dept_badges</code> table of V007.
 */
@SuppressWarnings({ "all", "unchecked", "rawtypes", "this-escape" })
public class DeptBadges extends TableImpl<DeptBadgesRecord> {

    private static final long serialVersionUID = 1L;

    /**
     * The reference instance of <code>dept_badges</code>
     */
    public static final DeptBadges DEPT_BADGES = new DeptBadges();

    /**
     * The class holding records for this type
     */
    @Override
    public Class<DeptBadgesRecord> getRecordType() {
        return DeptBadgesRecord.class;
    }

    /**
     * The column <code>dept_badges.department_id</code>.
     */
    public final TableField<DeptBadgesRecord, UUID> DEPARTMENT_ID = createField(DSL.name("department_id"), SQLDataType.UUID.nullable(false), this, "");

    /**
     * The column <code>dept_badges.name</code>.
     */
    public final TableField<DeptBadgesRecord, String> NAME = createField(DSL.name("name"), SQLDataType.CLOB.nullable(false), this, "");

    /**
     * The column <code>dept_badges.level</code>.
     */
    public final TableField<DeptBadgesRecord, Integer> LEVEL = createField(DSL.name("level"), SQLDataType.INTEGER.nullable(false), this, "");

    private DeptBadges(Name alias, Table<DeptBadgesRecord> aliased) {
        this(alias, aliased, (Field<?>[]) null, null);
    }

    private DeptBadges(Name alias, Table<DeptBadgesRecord> aliased, Field<?>[] parameters, Condition where) {
        super(alias, null, aliased, parameters, DSL.comment(""), TableOptions.table(), where);
    }

    /**
     * Create an aliased <code>dept_badges</code> table reference
     */
    public DeptBadges(String alias) {
        this(DSL.name(alias), DEPT_BADGES);
    }

    /**
     * Create an aliased <code>dept_badges</code> table reference
     */
    public DeptBadges(Name alias) {
        this(alias, DEPT_BADGES);
    }

    /**
     * Create a <code>dept_badges</code> table reference
     */
    public DeptBadges() {
        this(DSL.name("dept_badges"), null);
    }

    @Override
    public Schema getSchema() {
        return aliased() ? null : DefaultSchema.DEFAULT_SCHEMA;
    }

    @Override
    public UniqueKey<DeptBadgesRecord> getPrimaryKey() {
        return Keys.DEPT_BADGES_PKEY;
    }

    @Override
    public DeptBadges as(String alias) {
        return new DeptBadges(DSL.name(alias), this);
    }

    @Override
    public DeptBadges as(Name alias) {
        return new DeptBadges(alias, this);
    }

    @Override
    public DeptBadges as(Table<?> alias) {
        return new DeptBadges(alias.getQualifiedName(), this);
    }

    /**
     * Rename this table
     */
    @Override
    public DeptBadges rename(String name) {
        return new DeptBadges(DSL.name(name), null);
    }

    /**
     * Rename this table
     */
    @Override
    public DeptBadges rename(Name name) {
        return new DeptBadges(name, null);
    }

    /**
     * Rename this table
     */
    @Override
    public DeptBadges rename(Table<?> name) {
        return new DeptBadges(name.getQualifiedName(), null);
    }

    /**
     * Create an inline derived table from this table
     */
    @Override
    public DeptBadges where(Condition condition) {
        return new DeptBadges(getQualifiedName(), aliased() ? this : null, null, condition);
    }

    /**
     * Create an inline derived table from this table
     */
    @Override
    public DeptBadges where(Collection<? extends Condition> conditions) {
        return where(DSL.and(conditions));
    }

    /**
     * Create an inline derived table from this table
     */
    @Override
    public DeptBadges where(Condition... conditions) {
        return where(DSL.and(conditions));
    }

    /**
     * Create an inline derived table from this table
     */
    @Override
    public DeptBadges where(Field<Boolean> condition) {
        return where(DSL.condition(condition));
    }

    /**
     * Create an inline derived table from this table
     */
    @Override
    @PlainSQL
    public DeptBadges where(SQL condition) {
        return where(DSL.condition(condition));
    }

    /**
     * Create an inline derived table from this table
     */
    @Override
    @PlainSQL
    public DeptBadges where(@Stringly.SQL String condition) {
        return where(DSL.condition(condition));
    }

    /**
     * Create an inline derived table from this table
     */
    @Override
    @PlainSQL
    public DeptBadges where(@Stringly.SQL String condition, Object... binds) {
        return where(DSL.condition(condition, binds));
    }

    /**
     * Create an inline derived table from this table
     */
    @Override
    @PlainSQL
    public DeptBadges where(@Stringly.SQL String condition, QueryPart... parts) {
        return where(DSL.condition(condition, parts));
    }

    /**
     * Create an inline derived table from this table
     */
    @Override
    public DeptBadges whereExists(Select<?> select) {
        return where(DSL.exists(select));
    }

    /**
     * Create an inline derived table from this table
     */
    @Override
    public DeptBadges whereNotExists(Select<?> select) {
        return where(DSL.notExists(select));
    }
}
