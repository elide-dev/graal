package demo;
import com.oracle.truffle.api.TruffleLanguage;
import com.oracle.truffle.api.staticobject.*;
import org.graalvm.polyglot.Context;

public class Shape {
 @TruffleLanguage.Registration(id="shape",name="Shape")
 public static final class Language extends TruffleLanguage<Object> {
  static final LanguageReference<Language> REF=LanguageReference.create(Language.class);
  protected Object createContext(Env env){return this;}
 }
 public static void main(String[] args){
  try(Context c=Context.newBuilder("shape").allowExperimentalOptions(true).option("engine.StaticObjectStorageStrategy","array-based").build()){
   c.initialize("shape"); c.enter();
   try{
    Language l=Language.REF.get(null);
    var p=new DefaultStaticProperty("value");
    var n=new DefaultStaticProperty("count");
    var shape=StaticShape.newBuilder(l).property(p,Object.class,false).property(n,int.class,false).build();
    var q=new DefaultStaticProperty("other");
    var child=StaticShape.newBuilder(l).property(q,Object.class,false).build(shape);
    for(int i=0;i<50000;i++){
     var first=shape.getFactory().create();
     var obj=child.getFactory().create();
     p.setObject(first,obj); p.setObject(obj,first); n.setInt(obj,i); q.setObject(obj,shape);
     if(p.getObject(first)!=obj||p.getObject(obj)!=first||q.getObject(obj)!=shape||n.getInt(obj)!=i)throw new AssertionError();
    }
    System.out.println("50000 shape pairs passed");
   }finally{c.leave();}
  }
 }
}
