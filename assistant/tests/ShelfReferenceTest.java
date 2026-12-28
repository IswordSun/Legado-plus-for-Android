package org.legado.companion;

public final class ShelfReferenceTest {
    private static void check(boolean condition) {
        if (!condition) throw new AssertionError();
    }
    public static void main(String[] args) {
        String site = "reader.example.invalid";
        String url = "https://" + site;
        String id = "7345678901234567890";
        check(ShelfReference.id(url+"/page/"+id+"?private=drop#fragment",site,false).equals(id));
        check(ShelfReference.id(url+"/reader/"+id+"/",site,true).equals(id));
        for (String bad : new String[]{"http://"+site+"/page/1", url+"/reader/1",
                url+".example.com/page/1", url+"@other.invalid/page/1", url+":443/page/1",
                url+"/page/1%20", url+"/page/1/../2",url+"/page/1234567890123456789012345",
                url+"/page/1%","", "123", "https://name@"+site+"/page/1"}) {
            check(ShelfReference.id(bad,site,false).isEmpty());
        }
        check(ShelfReference.validTitle("海岛来信"));
        check(!ShelfReference.validTitle("海岛\n来信"));
        check(!ShelfReference.validTitle("https://example.invalid"));
        check(!ShelfReference.validTitle("书\u202e名"));
        System.out.println("PASS public identifiers, exact origin, ignored query and blocked invalid titles");
    }
}
