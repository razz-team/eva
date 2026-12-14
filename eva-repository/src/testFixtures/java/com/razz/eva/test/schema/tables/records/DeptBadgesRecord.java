package com.razz.eva.test.schema.tables.records;

import java.util.UUID;

import com.razz.eva.test.schema.tables.DeptBadges;
import com.razz.jooq.record.BaseEntityRecord;
import org.jooq.Record2;
import org.jooq.impl.UpdatableRecordImpl;


/**
 * Written by hand in the shape jOOQ generates, for the <code>dept_badges</code> record of V007.
 */
@SuppressWarnings({ "all", "unchecked", "rawtypes", "this-escape" })
public class DeptBadgesRecord extends UpdatableRecordImpl<DeptBadgesRecord> implements BaseEntityRecord {

    private static final long serialVersionUID = 1L;

    /**
     * Setter for <code>dept_badges.department_id</code>.
     */
    public DeptBadgesRecord setDepartmentId(UUID value) {
        set(0, value);
        return this;
    }

    /**
     * Getter for <code>dept_badges.department_id</code>.
     */
    public UUID getDepartmentId() {
        return (UUID) get(0);
    }

    /**
     * Setter for <code>dept_badges.name</code>.
     */
    public DeptBadgesRecord setName(String value) {
        set(1, value);
        return this;
    }

    /**
     * Getter for <code>dept_badges.name</code>.
     */
    public String getName() {
        return (String) get(1);
    }

    /**
     * Setter for <code>dept_badges.level</code>.
     */
    public DeptBadgesRecord setLevel(Integer value) {
        set(2, value);
        return this;
    }

    /**
     * Getter for <code>dept_badges.level</code>.
     */
    public Integer getLevel() {
        return (Integer) get(2);
    }

    // -------------------------------------------------------------------------
    // Primary key information
    // -------------------------------------------------------------------------

    @Override
    public Record2<UUID, String> key() {
        return (Record2) super.key();
    }

    // -------------------------------------------------------------------------
    // Constructors
    // -------------------------------------------------------------------------

    /**
     * Create a detached DeptBadgesRecord
     */
    public DeptBadgesRecord() {
        super(DeptBadges.DEPT_BADGES);
    }

    /**
     * Create a detached, initialised DeptBadgesRecord
     */
    public DeptBadgesRecord(UUID departmentId, String name, Integer level) {
        super(DeptBadges.DEPT_BADGES);

        setDepartmentId(departmentId);
        setName(name);
        setLevel(level);
        resetTouchedOnNotNull();
    }
}
