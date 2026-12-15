package org.sensepitch.edge;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.sensepitch.edge.config.RecordConstructor;

/// Sets the values of environment variables in a config record builder. The nested records start
/// with their defaults, see [RecordConstructor#builder(Class, ProxyEnvironment)].
///
/// Names: the caller gives the prefix, [Main] uses `SENSEPITCH_EDGE_`. A camelCase component is
/// written in UPPER_SNAKE_CASE, and the components of nested records are joined with `_`, e.g.
/// `SENSEPITCH_EDGE_LISTEN_ADDRESS` for `listen.address`.
///
/// - List items are numbered from `0` without gaps, the first missing number ends the list: a
///   record as `<NAME>_<i>_<FIELD>`, a string as `<NAME>_<i>`.
/// - Map entries are numbered the same way, the key is `<NAME>_<i>_KEY`. The value is
///   `<NAME>_<i>_VALUE` for a string, or the fields of the record, `<NAME>_<i>_<FIELD>`. A string
///   key without its value is rejected.
///
/// @author Jens Wilke
public class EnvInjector {

  private EnvInjector() {}

  /// Injects with the defaults of the environment of this JVM
  public static Object injectFromEnv(String prefix, Map<String, String> env, Object targetBuilder)
      throws Exception {
    return injectFromEnv(prefix, env, ProxyEnvironment.current(), targetBuilder);
  }

  /// Injects the variables starting with `prefix` and builds the record. A value the record
  /// refuses fails with an [IllegalArgumentException] naming the record and `<prefix>*`, see
  /// [RecordConstructor#build(Object, String)].
  ///
  /// @param environment for the defaults of nested records that depend on it
  public static Object injectFromEnv(
      String prefix, Map<String, String> env, ProxyEnvironment environment, Object targetBuilder)
      throws Exception {
    Class<?> clazz = targetBuilder.getClass();
    for (Method method : clazz.getMethods()) {
      if (!isEligible(method)) {
        continue;
      }
      String methodName = method.getName();
      String envName = prefix + toEnvVarName(methodName);
      Object value;
      Class<?> paramType = method.getParameterTypes()[0];
      if (paramType.isRecord() && hasSettingsWithPrefix(env, envName)) {
        Object nestedTarget = RecordConstructor.builder(paramType, environment);
        value = injectFromEnv(envName + "_", env, environment, nestedTarget);
      } else if (paramType.isAssignableFrom(List.class)) {
        List<Object> list = handleList(env, environment, method, envName);
        if (list.isEmpty()) continue;
        value = list;
      } else if (paramType.isAssignableFrom(Map.class)) {
        Map<String, Object> map = handleMap(env, environment, method, envName);
        if (map.isEmpty()) continue;
        value = map;
      } else {
        String envValue = env.get(envName);
        if (envValue == null) {
          continue;
        }
        value = parseValue(envName, envValue, paramType);
      }
      try {
        method.invoke(targetBuilder, value);
      } catch (Exception e) {
        throw new RuntimeException(
            "Failed to inject env var " + envName + " into " + methodName, e);
      }
    }
    // the builders are nested in their records
    return RecordConstructor.build(
        targetBuilder,
        "Invalid " + clazz.getEnclosingClass().getSimpleName() + " from " + prefix + "*");
  }

  private static List<Object> handleList(
      Map<String, String> env, ProxyEnvironment environment, Method method, String envName)
      throws Exception {
    ParameterizedType pt = (ParameterizedType) method.getGenericParameterTypes()[0];
    Class targetType = (Class) pt.getActualTypeArguments()[0];
    List<Object> list = new ArrayList<>();
    if (targetType.equals(String.class) && env.containsKey(envName)) {
      String[] sa = env.get(envName).split(",");
      list.addAll(Arrays.asList(sa));
    } else {
      if (targetType.isRecord()) {
        for (int i = 0; true; i++) {
          String indexPrefix = envName + "_" + i + "_";
          if (hasSettingsWithPrefix(env, indexPrefix)) {
            Object nestedTarget = RecordConstructor.builder(targetType, environment);
            list.add(injectFromEnv(indexPrefix, env, environment, nestedTarget));
          } else {
            break;
          }
        }
      } else {
        for (int i = 0; true; i++) {
          String indexPrefix = envName + "_" + i;
          String value = env.get(indexPrefix);
          if (value == null) {
            break;
          }
          list.add(parseValue(indexPrefix, value, targetType));
        }
      }
    }
    return list;
  }

  private static Map<String, Object> handleMap(
      Map<String, String> env, ProxyEnvironment environment, Method method, String envName)
      throws Exception {
    ParameterizedType pt = (ParameterizedType) method.getGenericParameterTypes()[0];
    Class targetType = (Class) pt.getActualTypeArguments()[1];
    Map<String, Object> map = new LinkedHashMap<>();
    for (int i = 0; true; i++) {
      String indexPrefix = envName + "_" + i + "_";
      if (targetType == String.class) {
        // a string map has no key in the value, so key and value are separate variables:
        // <NAME>_<i>_KEY and <NAME>_<i>_VALUE
        String key = env.get(indexPrefix + "KEY");
        if (key == null) {
          break;
        }
        String value = env.get(indexPrefix + "VALUE");
        if (value == null) {
          throw new IllegalArgumentException("Missing env var " + indexPrefix + "VALUE");
        }
        map.put(key, value);
      } else if (hasSettingsWithPrefix(env, indexPrefix)) {
        Object nestedTargetBuilder = RecordConstructor.builder(targetType, environment);
        Object obj = injectFromEnv(indexPrefix, env, environment, nestedTargetBuilder);
        if (obj instanceof HasKey objWithKey) {
          if (objWithKey.key() == null) {
            // a null key would fail later without naming the variable
            throw new IllegalArgumentException("Missing env var " + indexPrefix + "KEY");
          }
          map.put(objWithKey.key(), obj);
        } else {
          throw new IllegalArgumentException("Map value needs to have key, :" + obj.getClass());
        }
      } else {
        break;
      }
    }
    return map;
  }

  private static boolean hasSettingsWithPrefix(Map<String, String> eng, String prefix) {
    for (Map.Entry<String, String> entry : eng.entrySet()) {
      if (entry.getKey().startsWith(prefix)) {
        return true;
      }
    }
    return false;
  }

  /// must be instance, public, one-param, non-equals
  private static boolean isEligible(Method m) {
    return Modifier.isPublic(m.getModifiers())
        && !Modifier.isStatic(m.getModifiers())
        && m.getParameterCount() == 1
        && !"equals".equals(m.getName())
        && !"wait".equals(m.getName());
  }

  private static String toEnvVarName(String camelCase) {
    StringBuilder sb = new StringBuilder();
    for (int i = 0; i < camelCase.length(); i++) {
      char ch = camelCase.charAt(i);
      if (Character.isUpperCase(ch) && i > 0) {
        sb.append('_');
      }
      sb.append(Character.toUpperCase(ch));
    }
    return sb.toString();
  }

  /// A flag takes the words of the YAML, see [RecordConstructor#parseFlag(String)].
  ///
  /// A number or a flag that cannot be parsed fails with an [IllegalArgumentException] naming the
  /// variable, without cause: the exception of the parser repeats the value, which may be a secret
  ///
  /// @param envName the name of the variable, for the message
  private static Object parseValue(String envName, String str, Class<?> type) {
    if (type == int.class || type == Integer.class) {
      try {
        return Integer.parseInt(str);
      } catch (NumberFormatException e) {
        throw new IllegalArgumentException(
            "Env var " + envName + " " + RecordConstructor.INT_EXPECTED);
      }
    } else if (type == long.class || type == Long.class) {
      try {
        return Long.parseLong(str);
      } catch (NumberFormatException e) {
        throw new IllegalArgumentException(
            "Env var " + envName + " " + RecordConstructor.LONG_EXPECTED);
      }
    } else if (type == boolean.class || type == Boolean.class) {
      Boolean flag = RecordConstructor.parseFlag(str);
      if (flag == null) {
        throw new IllegalArgumentException(
            "Env var " + envName + " " + RecordConstructor.BOOLEAN_EXPECTED);
      }
      return flag;
    } else if (type == String.class) {
      return str;
    }
    throw new IllegalArgumentException("Unsupported type " + type);
  }
}
