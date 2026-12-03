package com.trydent.stackedrecents;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;

/** Small reflection helpers for hidden framework and app members. */
final class Refl {
    private Refl() {}

    static Field field(Class<?> c, String name) throws NoSuchFieldException {
        for (Class<?> k = c; k != null; k = k.getSuperclass()) {
            try {
                Field f = k.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (NoSuchFieldException ignored) {
            }
        }
        throw new NoSuchFieldException(c.getName() + "." + name);
    }

    @SuppressWarnings("unchecked")
    static <T> T get(Object o, String name) {
        try {
            return (T) field(o.getClass(), name).get(o);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    static void set(Object o, String name, Object value) {
        try {
            field(o.getClass(), name).set(o, value);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    static Method method(Class<?> c, String name, Class<?>... params) throws NoSuchMethodException {
        for (Class<?> k = c; k != null; k = k.getSuperclass()) {
            try {
                Method m = k.getDeclaredMethod(name, params);
                m.setAccessible(true);
                return m;
            } catch (NoSuchMethodException ignored) {
            }
        }
        throw new NoSuchMethodException(c.getName() + "." + name);
    }

    /** Finds a method by name and parameter count (for parameters whose types are app classes). */
    static Method methodByArity(Class<?> c, String name, int arity) throws NoSuchMethodException {
        for (Class<?> k = c; k != null; k = k.getSuperclass()) {
            for (Method m : k.getDeclaredMethods()) {
                if (m.getName().equals(name) && m.getParameterCount() == arity) {
                    m.setAccessible(true);
                    return m;
                }
            }
        }
        throw new NoSuchMethodException(c.getName() + "." + name + "/" + arity);
    }

    @SuppressWarnings("unchecked")
    static <T> T call(Object o, String name, Class<?>[] types, Object... args) {
        try {
            return (T) method(o.getClass(), name, types).invoke(o, args);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    @SuppressWarnings("unchecked")
    static <T> T call(Object o, String name) {
        return call(o, name, new Class<?>[0]);
    }

    static Constructor<?> onlyCtor(Class<?> c) {
        Constructor<?>[] cs = c.getDeclaredConstructors();
        cs[0].setAccessible(true);
        return cs[0];
    }
}
