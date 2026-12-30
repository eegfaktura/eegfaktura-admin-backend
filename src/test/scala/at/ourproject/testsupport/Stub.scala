package at.ourproject.testsupport

import java.lang.reflect.{InvocationHandler, Method, Proxy}

object Stub {
  /** An instance of a Java interface that answers with `answer(method name, arguments)`; a call it lacks fails the test. */
  def apply[T](iface: Class[T])(answer: PartialFunction[(String, List[AnyRef]), Any]): T =
    Proxy.newProxyInstance(iface.getClassLoader, Array[Class[_]](iface), new InvocationHandler {
      override def invoke(p: AnyRef, m: Method, args: Array[AnyRef]): AnyRef =
        answer((m.getName, Option(args).map(_.toList).getOrElse(Nil))).asInstanceOf[AnyRef]
    }).asInstanceOf[T]
}
